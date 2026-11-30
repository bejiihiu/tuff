# Chunk generation rental

Parallel capable generation stages run their bodies on threads rented from the compute pool. Moonrise
still owns everything that makes chunk generation correct: the stage order, the ticket priorities, the
area lock, the IO and every decision that depends on a neighbouring chunk. The rental only changes
where one stage's `Runnable` executes.

This page describes what is rented today, what deliberately is not, and the contracts the adapter has
to keep so a crash or a stuck chunk cannot come out of it.

## What is rented and what is not

`ChunkTaskScheduler.parallelGenExecutor` is replaced by
[`TuffChunkGen`](../../tuff-server/src/main/java/kz/bejiihiu/tuff/async/gen/TuffChunkGen.java), which
returns a `RentedChunkExecutor`. The split between rented and Moonrise work is made on the **create
path**, not on a list of status names:

| Moonrise call | Path | Rented |
| --- | --- | --- |
| `createTask(run, priority)` | a `moonrise$isParallelCapable()` status (`ChunkUpgradeGenericStatusTask`) | yes |
| `createTask(run, priority, subOrder, stream)` | `AreaDependentQueue`, used for FEATURES, SPAWN and, through Starlight, LIGHT | no, ever |

The second path is the one that holds an area lock and can write into a neighbour chunk. Keeping it on
Moonrise is what keeps the write radius guarantee, the `Detected setBlock in a far chunk` guard and the
"two overlapping areas never run at once" rule true. Renting it is a separate, later step with its own
gates.

## The compute consumer

Rented work is submitted as the `chunk-generation` consumer with the `CHUNK_GENERATION` task type.

The adapter is installed when a chunk system is created. The consumer id is a separate step: the engine
registers it at start because the template carries a `consumers.chunk-generation` section; if that
section is removed, the adapter registers the id on the first parallel-capable stage that actually rents
a worker. Until then `/tuff compute consumers` shows the id (with the section) or does not list it at all
(without the section).

- Rented capacity is a concurrency limit on the consumer. With no configured section the adapter registers
  `max(1, Moonrise worker count)` as an absolute limit, which is the generation parallelism the server was
  already sized for.
- If `async-compute.consumers.chunk-generation` already exists - it ships in `config/tuff.yml` - that
  policy is kept as it is. A whole number there is absolute; a decimal is a share of the execution
  capacity. `/tuff gen` reports the limit that was actually resolved.
- Queue wait expiry is off (`max-queue-wait-seconds: 0` means "no expiry", not "wait zero"). A chunk
  that waited too long must never be dropped, because the player behind it would wait forever.
- Overflow is `reject`. A refused submission is not an error: it goes to Moonrise's own queue.

### Accounting: no double count

`chunk-worker` is **not** a granted pool. The thread layer subtracts the live size of Moonrise's worker
pool from the processor budget, and the rented capacity is the consumer above on the compute pool. The
two numbers describe two different things:

- `chunk-worker` = threads Moonrise's own pool holds (a deduction);
- `chunk-generation` = rented slots inside the compute pool (a consumer limit).

Nothing adds a second grant, so `Σ capacities ≤ usable` stays true with or without the rental. The
adapter creates no thread of its own; a static guard test scans this package for raw thread creation.

## Priority and the queue move

Moonrise's nine levels are collapsed onto the compute scale: `BLOCKING`, `HIGHEST`, `HIGHER` and `HIGH`
become `CRITICAL`; everything else becomes `HIGH`. No generation task is ever mapped to `LOW`, because
the virtual lane owns `LOW` and a chunk body must not run there.

A ticket priority change reaches the adapter through `ChunkUpgradeGenericStatusTask.setPriority` and is
applied as a **move** inside the compute queue
(`ComputeTaskHandle.setPriority` → `ComputeQueue.reprioritise`). The move keeps the submission sequence
and the acceptance timestamp, so:

- a task that already waited keeps the aging it earned;
- among equal levels it keeps its place instead of being pushed to the back.

A move is refused once a worker claimed the entry. That is the same window Moonrise already has: a task
claimed microseconds ago keeps the level it was claimed with.

## Cancellation

`PrioritisedTask.cancel()` may return `true` only when the body will never start. Moonrise reacts to
`true` by completing the stage itself (`complete(null, null)`), and a body that also completes it throws
`IllegalStateException("Already completed")`, which the chunk system turns into an unrecoverable failure
and a crash report.

The adapter therefore owns one compare-and-set gate ("the body started") shared by the body wrapper,
`cancel()` and `execute()`. Exactly one of them wins:

| Situation | Result |
| --- | --- |
| cancelled before the body starts | `cancel()` returns `true`, the body never runs, Moonrise completes the stage |
| cancelled while the body runs | `cancel()` returns `false`, the body owns the completion |
| the compute engine starts a task after the gate was won by `cancel()` | the wrapper returns immediately and no Moonrise body runs |

The compute engine reports a cancel of a *running* task as successful (it only sets a cooperative flag),
which is exactly why the adapter does not pass cancellation through without the gate.

## Failure path: Moonrise's queue, never inline

`queue()` can be called from a region tick thread (ticket updates schedule the next stage there).
Running the body inline would put world generation on a region thread, so the adapter never does it.
Every refusal ends in Moonrise's own executor:

| Event | What happens |
| --- | --- |
| no engine, engine not running, rental closed, adapter halted | the task is created on Moonrise's executor and queued there |
| `ComputeRejectedException` (queue full, priority or type not allowed) | same |
| `ComputeShutdownException` | same |
| any other `RuntimeException` from submission | same, and logged once per occurrence |
| the engine cancels an accepted task before it started (shutdown, consumer unregistered) | the body is handed back to Moonrise's queue, exactly once |

The last row is what keeps a compute shutdown from breaking the stage chain: without it the chunk holder
would still hold the generation task, neighbours would wait for it and the save would never see the
chunk.

## Shutdown order

The server stops the compute engine before the chunk system, so the rental has to be closed and drained
first. `MinecraftServer.stopServer` calls
`TuffChunkGen.awaitRentalDrain(10s)` immediately before `ComputeBootstrap.stop()`:

1. the rental is closed, so every later stage task goes to Moonrise's queue;
2. the hook waits until no rented body is running **and** no accepted stage is still waiting in the
   compute queue, bounded at ten seconds;
3. whatever is still queued when the wait ends is handed back: the queued engine task is cancelled, its
   handle completes, and the adapter's completion handler puts the body on Moonrise's queue - the same
   path a dropped engine takes. A task that started in the meantime keeps running;
4. one line is logged (the warning names the running and still-queued counts), and then the compute
   engine stops.

The chunk system then halts on its own schedule. The adapter's `isActive()` counts rented bodies, so the
sixty second halt wait cannot return while a body is still writing its `ProtoChunk`, and the save starts
after that.

## Commands

| Form | Shows |
| --- | --- |
| `/tuff gen`, `/tuff gen status` | rented/limit against the consumer, queue depth, fallback and refusal counters, priority moves, cancellations before start and bodies that reached the gate after a cancel. Three lines. `rented` counts submissions the engine accepted; while it is zero the third line names the cause: `(N submission(s) refused, those stages went to Moonrise)` when the engine refused, `(no stage is renting: N task(s) came back from the engine to Moonrise)` when accepted work was handed back, `(no stage is renting: every stage so far stays on Moonrise)` when only the fallback moved, and `(nothing rented yet: no generation stage has been submitted)` when nothing asked at all. `moonrise` counts area-dependent stages too, so it rises on a healthy server |
| `/tuff gen digest [radius]` | hashes a square of chunks around chunk `0,0` and writes `debug/gen-digest/seed-<seed>-r<radius>.txt` |

`/tuff gen digest` reads chunks on the region thread that owns them and never loads anything. A chunk
that is not loaded is written as `MISSING` so a harness that forgot its `forceload` fails loudly. The
file has a header (world, dimension, seed, generator, biome source, radius) and one line per chunk:

```
x z <persistedStatus> sha256(SerializableChunkData.copyOf(level, chunk).write())
```

The header is not hashed; the block of chunk lines is, and its digest is printed as `sha256:` on the
command and as `# sha256=` in the file. Two runs with the same seed compare on that value.

## The stage gate

1. Start the stand with the same `level-seed` and the same chunk generation configuration.
2. `forceload add` the square you want to compare (radius 16 is 33×33 = 1089 chunks, which covers the
   1,000 chunk gate).
3. Wait until generation stops - the chunk generation counter stops growing for a minute.
4. `/tuff gen digest 16` and keep `debug/gen-digest/seed-<seed>-r16.txt`.
5. Repeat on the other build and compare `# sha256=` plus the `MISSING` count.

Additional checks that belong to the same run:

- `/tuff gen` shows `rented` above zero, and `refused`/`degraded` is either zero or explained by the
  log line that names the reason;
- no `Detected setBlock in a far chunk` in the log. Area dependent stages never run on the rental, so a
  warning here would mean the discriminator is broken, not that the rental is slow;
- `WAITING_CHUNKS` does not grow monotonically after the digest.

## Deliberately not done yet

- **Area dependent stages** (FEATURES, SPAWN, LIGHT) stay on Moonrise. Renting them needs the
  overlapping-area debug counter and its own far chunk gate.
- **Load executor**: `loadExecutor` still belongs to Moonrise. The same adapter would work, but the read
  path has different gate evidence and is not part of this step.
- **Per-chunk batching**: one rental submission per stage, no batching window.
- **No global default change**: `chunk-system.worker-threads` is untouched. `1` is the documented tuning
  preset for a stand that wants the rented pool to be the only generation parallelism (Moonrise's own
  workers would otherwise sit idle and still be subtracted from the budget); it is measured on the stand,
  never forced by the server.

## Tuning

| Knob | Effect |
| --- | --- |
| `async-compute.consumers.chunk-generation.max-concurrent: 4` | absolute rented capacity; the number to raise on a wide machine after measuring |
| `async-compute.consumers.chunk-generation.fair-share-weight: 2.0` | generation gets twice the dispatch turns of background compute while the queue is contended |
| `paper-global.yml: chunk-system.worker-threads: 1` | preset for a stand that wants one generation parallelism instead of two pools; costs nothing per chunk and is reversible |

A relative value such as `0.6` is a share of `platform workers + virtual permits`, not an absolute
number. It works, but the resolved limit then follows a pool resize; an absolute number is easier to
reason about on a stand.

## Known gaps

- A task claimed by a compute worker microseconds before a ticket priority change keeps the old level.
  Moonrise has the same window in its own queue.
- Cross-area dispatch order can differ from Moonrise's sub-order because the compute queue orders by
  submission sequence. The fixed promises - no overlap, FIFO inside one area - hold; a global FIFO
  across areas was never promised.
- One consumer is shared by every world, so generation from several worlds competes for one limit.
  `/tuff gen` sums the adapters; per-world split is in the world label of the log line.
