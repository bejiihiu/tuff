# Operations

## What is logged

The compute module logs through the server logger; the configuration layer uses the `Tuff/ComputeConfig`
logger. There is no periodic "pool status" log line — use the metrics API or JFR for that.

| Logger | Level | Message | Meaning |
| --- | --- | --- | --- |
| `Tuff/ComputeConfig` | INFO | `Created the default compute configuration at …` | First start; the template was written |
| `Tuff/ComputeConfig` | INFO | `Compute configuration loaded from …` | Startup read succeeded |
| `Tuff/ComputeConfig` | INFO | `Compute configuration reloaded, nothing changed` | Reload with an identical effective tree |
| `Tuff/ComputeConfig` | INFO | `Compute configuration reloaded, N change(s): …` | Reload changed N dotted keys |
| `Tuff/ComputeConfig` | WARN | `Compute config: <key>: <detail>` | One validation problem; the key or section fell back |
| `Tuff/ComputeConfig` | WARN | `These compute settings take effect after a restart: …` | Changed keys the live pool cannot adopt |
| `Tuff/ComputeConfig` | WARN | `Compute configuration was not reloaded, the scheduler keeps its previous settings` | The file could not be parsed at all |
| `Tuff/ComputeConfig` | ERROR | `Failed to apply the compute configuration to the scheduler` | The apply hook threw; the snapshot stays published |
| `Tuff/Compute` | INFO | `Tuff compute enabled: <sizing> (requested R, processor budget B, source S), queue capacity C, scheduling T` | Engine created and installed before plugins |
| `Tuff/Compute` | INFO | `Tuff compute: processor budget B of C (source S, ledger …)` or `(R region, K chunk, I IO threads, source ledger)` | Real budget applied after region startup |
| `Tuff/Compute` | INFO | `Tuff compute: fixed worker count N, the server processor budget of B is not applied` | Explicit `workers.threads`; the budget is ignored |
| `Tuff/Compute` | INFO | `Tuff compute: applied new consumer policies to …` | Live reload changed registered consumers |
| `Tuff/Compute` | INFO | `Tuff compute stopped in N ms` | Graceful stop completed before the world save |
| `Tuff/Compute` | ERROR | `Could not initialise/failed to start the Tuff compute engine; the server runs without it` | Bootstrap failure; status becomes `FAILED` |
| `Tuff/Compute` | ERROR | `The Tuff compute engine did not terminate within N ms; …` | Stop timeout; worker stacks are dumped, daemon threads end with the process |
| `Tuff/Compute` | WARN | `Could not read the server thread counts; the compute pool keeps its startup size` | Budget not applied after region startup |
| `Tuff/Compute` | WARN | `Could not apply the processor budget to the compute engine` | `applyProcessorBudget` failed; the pool keeps its size |
| `Tuff/Compute` | INFO | `Stopped the compute JFR recording on shutdown, wrote …` | An active recording was written during stop |
| `ComputeEngineImpl` | INFO | `compute processor budget changed from X to Y (target workers N, ceiling M)` | The platform applied a new CPU budget at runtime |
| `ComputeEngineImpl` | WARN | `compute scheduler terminated with N task(s) still running after the grace period; …` | Running bodies outlived the grace period; they are not interrupted and complete after termination |
| `DynamicWorkerPool` | ERROR | `could not create/start a worker thread` | Thread creation failed; the pool is short a worker |
| `DynamicWorkerPool` | WARN | `worker N escaped executeNext (attempt N)` | A loop bug escaped; three in a row retire the worker |
| `DynamicWorkerPool` | WARN | `workerStopped failed for worker N` | Cleanup failure while a worker exited |
| `QueueJanitor` | WARN | `compute janitor tick failed` | One housekeeping tick threw; the cadence continues |
| `ComputeEngineImpl` | WARN | `adaptive evaluation failed` | The controller threw; the limit holds |
| `ComputeEngineImpl` | ERROR | `compute janitor died` / `compute shutdown failed` | A housekeeping thread died unexpectedly |

Task failures are **not** logged. They go to the caller's future and are counted in `failedTasks`; a stack
trace in the log for every failed computation would be unusable under load. If you need them, attach a
logging failure handler in the plugin or record `tuff.compute.TaskFailed`.

## Command

`/tuff` is registered in the Paper command map at startup, survives `/reload`, and works from the console
and from players. It is split over two permissions, both granted to operators by default: the control
permission `tuff.command.compute` and the read-only diagnostics permission `tuff.command.scheduler`. A
sender holding only the read-only one is refused the other forms with a line that names
`tuff.command.compute`, and tab completion offers only the words that sender may run.

| Permission | What it grants |
| --- | --- |
| `tuff.command.compute` | every form of `/tuff`: the summary, the consumer, task and generation views, `threads`, every scheduler view, `reload`, `jfr start\|stop\|dump` and `scheduler reset` |
| `tuff.command.scheduler` | the read-only diagnostics only: `threads`, `scheduler` and `scheduler leases\|budget\|help` |

| Invocation | Action | Permission |
| --- | --- | --- |
| `/tuff`, `/tuff compute`, `/tuff status` | Summary | `tuff.command.compute` |
| `/tuff compute consumers` | Per-consumer breakdown, the region relief block and its trigger, then one block each for container slot diffs, loot unpacks, pathfinding searches, entity tracking, hopper parks and hopper clusters | `tuff.command.compute` |
| `/tuff compute tasks [n]` | Running tasks and the slowest recent completions | `tuff.command.compute` |
| `/tuff gen` | Rented chunk generation: rented/limit, queue depth, fallbacks and refusals, priority moves, cancellation counters. When `rented` is zero the third line names the cause: refused submissions, accepted work handed back to Moonrise, every stage so far on Moonrise, or nothing submitted yet | `tuff.command.compute` |
| `/tuff gen digest [radius]` | Hashes a square of chunks and writes `debug/gen-digest/seed-<seed>-r<radius>.txt` for an A/B run | `tuff.command.compute` |
| `/tuff compute reload`, `/tuff reload` | Re-read `config/tuff.yml` | `tuff.command.compute` |
| `/tuff compute jfr start\|stop\|dump` | Flight Recorder control | `tuff.command.compute` |
| `/tuff threads` | Thread layer summary, pools and their reasons | either permission |
| `/tuff scheduler` and its `leases`, `budget`, `help` views | Region scheduler report | either permission |
| `/tuff scheduler reset` | Zeroes the scheduler's A/B counters | `tuff.command.compute` |

The summary prints the scheduler state, live/busy/idle platform workers, concurrency limit and peak, the
lane line, queue depth and capacity, submitted/completed/failed/rejected/cancelled/expired counters,
throughput, queue-wait and execution averages with their longest values, the process CPU estimate, the
requested worker sizing with the live worker count, the queue and scheduling settings, the lane
settings the engine was created with, the recipe lookup cache counters and the redstone cascade
counters. It reads the public
`SchedulerMetrics` snapshot, which has no
percentiles, so the command shows averages and longest values only.

`consumers` prints, for every registered consumer, its policy (concurrency limit, weight, queue
bound, overflow policy, max wait), active/limit and queued/bound, the same counters, and wait/execution
averages. Below the table it prints the region relief block (in-flight/limit, reserve, requests,
accepted, completed, stale, inline fallbacks, failures, drops and the estimated saved time), then one
block per feature: the container slot diff (captures, applied, warm-ups, inline fallbacks, stale,
rejected, failed, packets and bytes assembled off the region), the loot unpack (submitted, applied,
inline by reason, stale, cancelled, replayed, failed, criteria), the pathfinding pipeline (submitted,
applied, stale, deduped, superseded, inline by reason, search percentiles, capture and apply time,
sections copied and reused), entity tracking (captures, applied, inline by reason, awaiting, stale,
rejected, failed, plans, packets and worker nanos), the hopper park (parks, skipped ticks split by
park, wake-ups by channel, refused foreign positions, hook failures) and the hopper clusters (clusters
seen, simulated, refusals split by reason, applied plan ticks and mutations, member ticks saved,
fingerprint time and checks, relief windows used, hook failures). `warm-ups` are the first broadcast
of every open menu, where there is nothing to apply yet; they are not refusals.

After those blocks it prints the overrun trigger: the registered work units, the
regions it tracks, the open windows, the entered/exited/abandoned windows, overrun and calm bodies,
suppressed openings, unit failures, the age of the last window and the busiest regions. The server
registers one unit, `block-entities`, so a stock server prints `1 work unit (block-entities)`; with
every unit unregistered the trigger still counts bodies and windows and offloads nothing.

`reload` sends `Reloading the compute configuration...` and then runs on the global tick thread. It reports
the number of changes, the consumer policies applied now, the keys that take effect after a restart and
every validation problem from `problems()`.

When the engine is not running — a failed startup, or the short window during shutdown — every subcommand
answers with the reason instead of an error. A startup failure points at the `Tuff/Compute` log; very early
in startup the state is "not initialized yet".

## Metrics

Read a point-in-time snapshot with `/tuff` or programmatically with `scheduler.metrics()`. Counters are
monotonic since the scheduler started; gauges describe the moment of capture; durations are averages over
the scheduler's lifetime. There is no metrics exporter: the command prints text and the Java API returns an
immutable snapshot. If the engine is not running, neither is available.

| Metric | Meaning | Watch for |
| --- | --- | --- |
| `submittedTasks` | Accepted submissions, including later cancelled ones | Growth rate = offered work |
| `completedTasks` / `failedTasks` | Finished successfully / with a throwable | A rising failure share means a task bug, not pool trouble |
| `rejectedTasks` | Refused submissions, never queued | Any sustained increase means backpressure is real |
| `cancelledTasks` | Cancelled after acceptance (any reason) | Spikes after deployment restarts are expected |
| `expiredTasks` | Cancelled because `max-queue-wait` elapsed | Non-zero means the consumer cannot keep up with its own production |
| `regionRelief` | Relief requests/accepted/completed/stale/inline fallbacks/drops and estimated saved time | High `inlineFallbacks` means the relief share, cap or wait is too tight; high `stale` means results arrive too late to be useful |
| `queuedTasks` / `queueCapacity` | Current depth / bound | Depth pinned at capacity is the clearest overload signal |
| `totalWorkers` | Live workers | Should follow load when sizing is automatic |
| `activeWorkers` | Workers inside a task | Compare with `concurrencyLimit`, not with `totalWorkers` |
| `idleWorkers` | Live workers minus workers inside a task body | Zero while the queue is non-empty means the pool is saturated. A worker parked at the gate or polling the queue counts as idle |
| `peakWorkers` | Highest live count since start | Shows whether the ceiling was ever reached |
| `concurrencyLimit` | Pool-wide permit count | Moves with the pool: the adaptive controller resizes the pool and the gate with the same number, so it sits at `totalWorkers` and is lower only while surplus workers retire after a shrink |
| `throughputPerSecond` | Finished tasks per second over `throughput-window-seconds` | Flat throughput while the queue grows is saturation, not demand |
| `cpuUtilization` | Process CPU load, `NaN` when unavailable | Includes tick threads, GC and JIT; never read it as pool utilisation |
| `averageQueueWait` / `longestQueueWait` | Wait before execution | `longest` catching the window in which a task was starved |
| `averageExecutionTime` / `longestExecutionTime` | Body duration | `longest` shows a task that holds a slot for too long |
| `consumers()` | Per-consumer counters, limits and active/queued counts | Find the subsystem that fills the queue |
| `lanes().virtual().running` / `.limit` | Virtual tasks executing now / `max-concurrent` | `running == limit` means the lane is full; queued work waits |
| `lanes().virtual().queued` | `LOW` entries plus spill-eligible `NORMAL` entries | The lane's own backlog, not the whole queue |
| `lanes().virtual().spilled` | Cumulative `NORMAL` tasks dispatched to the virtual lane | A rate, not a gauge; compare with `submitted()` over an interval |

Per-consumer snapshots expose `activeTasks`, `queuedTasks`, `concurrencyLimit`, `maxQueuedTasks`, the same
counter set and the same wait/execution statistics. A consumer whose `activeTasks` sits at its
`concurrencyLimit` while its `queuedTasks` grows is limited by its own policy, not by the pool.

### Reading pool state

| State | Signature | What to do |
| --- | --- | --- |
| Healthy under load | Queue near zero or draining, `activeWorkers <= concurrencyLimit`, `averageQueueWait` well below `averageExecutionTime`, no rejects | Nothing |
| Too small | Queue grows over minutes, `averageQueueWait` rises, `activeWorkers` equals `concurrencyLimit`, `idleWorkers` zero, throughput flat | Raise `max-threads`/`threads`, raise consumer limits, or reduce offered work. Check `peakWorkers` against `max-threads` |
| Overloaded | `queuedTasks` at capacity, `rejectedTasks` and/or `expiredTasks` climbing, wait far above execution, throughput not rising | Shed work (drop `LOW`, lower per-consumer bounds), shrink `max-queue-wait`, or add CPU. Raising capacity only buys memory pressure |
| Adaptive shrank the pool | `totalWorkers` and `concurrencyLimit` both below the configured ceiling and equal to each other, queue present, wait healthy, CPU headroom | The controller saw enough queue wait or utilisation and moved the size down; it grows back on the next loaded window. Check `tuff.compute.AdaptiveDecision` reasons, `target-utilization`, and whether `max-concurrency` caps the growth. There is no separate throttled state: a permit count below the worker count only exists while surplus workers retire |
| Wasting workers | `totalWorkers` high, `activeWorkers` near zero, queue empty for long periods | `min-threads` too high, keep-alive too long, or a fixed `threads` value larger than needed |
| One task hogging | `activeWorkers == limit`, queue present, `longestExecutionTime` orders of magnitude above the average | Split the task; there is no preemption and no watchdog |
| Queue bound hit per consumer | One consumer at `maxQueuedTasks`, others fine | The consumer's own limit is the bottleneck; raise it or fix its production rate |

### Reading the lanes line

`/tuff` prints one lane line followed by the lane settings the engine was created with:

```
lanes: platform 4/5 (3 busy, 1 idle) | virtual 12/64 (9 queued, 3 spilled)
```

The settings line names where `LOW` runs, when `NORMAL` may spill, the lane limit and both spill triggers.

- `platform live/limit` is `totalWorkers()` over `concurrencyLimit()`, with busy and idle workers in
  parentheses. `busy` is the number of workers inside a task body; `idle` is live minus busy, so a worker
  waiting at the gate or polling the queue is counted as idle.
- `virtual running/limit` is tasks executing now over `max-concurrent`. `running == limit` means the lane is
  full and eligible work is waiting in the queue.
- `virtual queued` is what the lane may claim right now: `LOW` entries plus
  `NORMAL` entries while the spill trigger is open. `NORMAL` work the platform lane can still take is not
  counted.
- `virtual spilled` is cumulative since scheduler start, not a gauge. A growing number means `NORMAL` work
  was executed by the virtual lane because the platform lane was saturated; the task does not leave the
  queue and a platform worker may still claim it first.

What to watch:

| Signal | Meaning | Action |
| --- | --- | --- |
| `virtual running == limit` and `queued` stable or growing | The lane is the bottleneck | Raise `max-concurrent` only if the tasks really block (IO, waiting) and the downstream can take more concurrency; otherwise the queue is doing its job |
| `spilled` rising under CPU-bound `NORMAL` work | CPU work is being picked up by virtual threads, which have no extra CPU parallelism | Add platform capacity (`workers.max-threads`/`threads`) or raise `spill-wait-millis`/`spill-queue-depth`; do not treat the lane as extra cores |
| Virtual tasks grow while `cpu` and tick times rise | Misrouted CPU work | Move that work to `NORMAL`/`HIGH` on the platform lane, or stop routing it to `LOW` |
| `queued > 0` but `running < limit` | The pump cannot claim: usually the consumer's resolved limit is reached | Check `consumers`: `activeTasks` at `concurrencyLimit` stops both lanes for that consumer |
| `virtual` counters all zero on a busy server | No `LOW` work and no spill condition | Expected for CPU-only workloads; look at `spill-wait-millis` and `spill-queue-depth` only if blocking work exists |

The overall queue wait includes tasks waiting for either lane; there is no separate per-lane latency
histogram in `SchedulerMetrics`.

A snapshot can be up to one `sample-interval-seconds` old for the queue and worker gauges; counters derived
from lifecycle events are current.

### Thread dumps

Workers are named `<thread-name-prefix>-N`. A dump therefore shows exactly how many workers exist and which
one is inside user code. `jcmd <pid> Thread.print` is enough; look for the prefix configured in
`async-compute.workers.thread-name-prefix`.

The janitor and adaptive timer appear as `…-janitor` and `…-adaptive`. If the pool is saturated and every
worker sits in the same plugin frame, the problem is the task body, not the queue.

## JFR

The scheduler emits `tuff.compute.*` events only with `async-compute.metrics.jfr: true`; with `jfr: false`
the hooks are no-ops even while a recording runs. Changing the key needs a restart.

`/tuff compute jfr start` creates one named recording (`tuff-compute`) from the JVM `default` configuration
with the `tuff.compute` category enabled. The recording is bounded to 30 minutes and 64 MB. It refuses when
the engine is not running, when Flight Recorder is unavailable, when `metrics.jfr` is false (the file would be
empty), or when another Tuff recording is already active.

`dump` writes a copy of the running recording without stopping it, `stop` stops it and writes the file, and
an active recording is written during server shutdown if nobody stopped it. Files go to
`debug/tuff-compute-<UTC timestamp>.jfr` under the server working directory; the command prints the absolute
path and size.

The same data can be recorded with the JDK tools, as long as `metrics.jfr` is enabled:

```bash
jcmd <pid> JFR.start name=tuff-compute settings=profile duration=120s filename=compute.jfr
jfr summary compute.jfr
jfr print --events tuff.compute.TaskFailed,tuff.compute.TaskRejected compute.jfr
```

On Windows use a normal path such as `C:\temp\compute.jfr`.

| Event | Fields | When it fires |
| --- | --- | --- |
| `tuff.compute.TaskSubmitted` | `taskId`, `consumerId`, `taskType`, `priority`, `queueDepth`, `taskLabel` | Accepted submission |
| `tuff.compute.TaskStarted` | `taskId`, `consumerId`, `taskType`, `priority`, `queueWaitNanos`, `activeTasks`, `taskLabel` | A task starts the body; `activeTasks` is that consumer's active count |
| `tuff.compute.TaskCompleted` | `taskId`, `consumerId`, `taskType`, `priority`, `executionNanos`, `taskLabel` | Successful finish |
| `tuff.compute.TaskFailed` | same plus `failureType`, `failureMessage` | Finish with a throwable |
| `tuff.compute.TaskCancelled` | `taskId`, `consumerId`, `reason`, `taskLabel` | Cancellation other than queue expiry |
| `tuff.compute.TaskQueueExpired` | `taskId`, `consumerId`, `taskLabel` | Queue wait limit reached |
| `tuff.compute.TaskRejected` | `consumerId`, `reason` | Refused submission |
| `tuff.compute.VirtualTask` | `taskId`, `consumerId`, `priority`, `queueWaitNanos`, `spilled`, `running`, `limit`, `taskLabel` | A task starts on the virtual lane; `spilled` is true for `NORMAL` work dispatched to the lane |
| `tuff.compute.QueueDepthSample` | `queuedTasks`, `capacity`, `fillRatio` | Every gauge sample |
| `tuff.compute.WorkerPoolState` | `totalWorkers`, `activeWorkers`, `idleWorkers`, `concurrencyLimit` | Every gauge sample, platform lane only |
| `tuff.compute.WorkerPoolResized` | `totalWorkers`, `concurrencyLimit` | When the sampled worker count changes |
| `tuff.compute.AdaptiveDecision` | `currentLimit`, `desiredLimit`, `minLimit`, `maxLimit`, `samples`, `averageQueueWaitNanos`, `averageExecutionNanos`, `p99QueueWaitNanos`, `utilization`, `reason` | Each adaptive evaluation that passed the cooldown checks |

Task events do not carry a lane field. A task is on the virtual lane when a `VirtualTask` with the same
`taskId` exists; join the two streams on `taskId`. `taskLabel` comes from the optional
`ComputeRequest#label`, trimmed to 64 characters, and is empty when the submission had none.

`AdaptiveDecision.reason` is the fastest way to answer "why is the pool not growing": `HOLD_CPU_BUDGET`,
`HOLD_STABLE`, `AT_MAXIMUM`, `EXPLICIT_WORKER_COUNT`, `INSUFFICIENT_SAMPLES`, `SHRINK_WAIT`, `SHRINK_IDLE`
and the rest name the exact branch.

There is no built-in per-task sampling or throttling on top of JFR's own settings. A profiling preset with
a low threshold will produce a lot of events on a busy server; use a custom recording with `threshold` if
size matters.

## Reading benchmark numbers

The JMH suite and its full tables are in [Benchmarks](benchmarks.md). Use the numbers for shape and
regression tracking, not as server SLAs:

- The wrapper costs roughly **0.4 µs per task** over a bare `execute(Runnable)`: 0.57 µs against 0.16 µs for
  an empty task, but only about 8% on a 4–6 µs body. Priorities, quotas, fair share and metrics are what that
  buys. Those two rows are from an earlier, unthrottled run; the latest run did not re-measure them.
- Submission alone is **278 ns** against a deep queue with the worker busy. Against a completely full target
  it is **195–207 ns** on the platform pool and about **1 µs** on the virtual lane (one notify to the pump);
  the cost does not grow with the pool size.
- Throughput on one worker (submit + execute) read 414 k ops/s for an empty body and 289 k for a ~0.6 µs body
  in the latest run, which is the throttled floor, not the scheduler: the same binary read 1.24 M and 849 k
  before the machine hit its power limit.
- CPU-bound scaling from 1 to 8 workers is **not usable from this run**: the first two warmup seconds read
  218 k / 1.04 M ops/s, every measured second read 58–114 k. Blocking work does scale with workers, because it
  is a `Thread.sleep` lane: 1 808 / 3 730 / 7 553 / 15 740 ops/s at 4 / 8 / 16 / 32 workers.
- Dispatch out of a deep queue costs **0.80–0.91 µs** per task at 1/4/16 consumers; 16 consumers add about
  **0.1 µs** because selection is `O(consumers)` per poll.
- `WEIGHTED_FAIR` costs ~0.1–0.2 µs per task over FIFO at four consumers; aging is not measurable.
- A refused submission costs **4.9 µs** with `REJECT` and **7.6 µs** with `DROP_OLDEST` (the handle and entry
  are allocated before the refusal, and eviction adds a cancellation). Queued cancellation is **1.53 µs** per
  handle, running cancellation ~3 µs p50 / ~20 µs p99, and a lane submit-and-evict **56 µs**. Rejection-heavy
  or cancel-heavy designs pay this per call.
- Idle latency is not capped by `scheduling.idle-wait-millis`: a submission signals an idle worker. On one
  worker, an empty task on an idle pool measures p50 **18–19 µs**, p90 **32–35 µs** and p99 **211–228 µs**,
  identical at 1 µs, 50 µs and 50 ms idle waits. The p99 tail is operating-system wake-up latency, not a
  scheduler decision. A `LOW` task pays another **0.06–0.1 ms** for the virtual-thread start.
- The virtual lane is throughput on blocking work, not only isolation: **3 404 / 13 030 / 44 976 ops/s** at
  `max-concurrent` 8 / 32 / 128 against 3 730 for eight platform workers, and a saturated blocking `NORMAL`
  backlog goes from 3 590 to 26 672 ops/s when spill is on. CPU work on the lane is ~2.0x slower.

The suite ran on one machine (a hot laptop), one fork, one run per scenario, and **the machine
power-throttled during the run** — inside a single fork the first warmup seconds are up to 3.7x faster than
every measured second. Compare rows inside one run only; do not carry absolute CPU rates between runs or
machines. `UnderLoadLatencyBenchmark` is excluded from the trusted set because both attempts stalled for over
fifteen minutes without output.

## Tuning playbook

Server-type presets, lane choices and the full symptom table are in [Tuning](tuning.md); this is the quick
version.

| Symptom | First knob | Then | Caveat |
| --- | --- | --- | --- |
| Queue grows, workers busy | `workers.max-threads` or `workers.threads` | `adaptive.max-concurrency` and `target-utilization` | More workers than the processor budget only adds context switches |
| Queue grows, workers idle | Consumer `max-concurrent` | `fair-share-weight` | A share is a cap, not a reservation; check which consumer is at its limit |
| Background work starves | `aging-interval-millis` | `max-aging-boost` | Aging lifts priority, it does not preempt running work |
| One consumer monopolises turns | `weighted-fair` + weights | Per-consumer `max-concurrent` | Weights only order dispatch while both queues have work |
| Rejections under bursts | `consumers.*.max-queued-tasks`, `queue.capacity` | Client-side shedding, `drop-oldest` for disposable work | Capacity is memory, not throughput; restart required to change it |
| Stale work runs too late | `max-queue-wait-seconds` | `drop-oldest` for the consumer | Expiry granularity is the janitor tick, 10–100 ms |
| Empty `LOW` task latency | `max-concurrent`/lane routing | Move latency-critical work to `CRITICAL`/`HIGH` on the platform lane | A virtual-thread start costs ~0.06–0.1 ms even on an idle lane; `idle-wait-millis` no longer caps platform latency |
| Latency spikes at constant load | `adaptive.target-utilization` | `decrease-factor` | The controller only moves a pool sized automatically (`threads: -1`), once per window |
| Pool shrinks too aggressively | `adaptive.decrease-factor` | `min-concurrency` | The floor is `max(min-concurrency, min-threads)` |
| Need per-task detail | `metrics.jfr: true` | A JFR recording around the incident | JFR adds allocation only while events are enabled |

Change one thing at a time. Most "the pool is slow" reports are either a task body holding a slot for
seconds or a consumer policy capping itself.

## Known limitations

These are deliberate, with the technical reason:

- **The virtual lane gives no CPU parallelism.** Virtual threads make blocking cheaper, not computation
  faster; CPU-bound work on the lane competes with the platform workers for the same cores and measured about
  2.0x slower than the platform pool at equal concurrency. On blocking work the lane is real capacity:
  throughput rises with `max-concurrent` (3 404 / 13 030 / 44 976 ops/s at 8 / 32 / 128) and stops only at the
  lane limit, the resolved consumer limit or the downstream system. At equal concurrency it matches the
  platform pool; above the worker count it keeps scaling where blocking is the bottleneck. Virtual threads
  also do not appear in a normal thread dump, so use the lane metrics rather than `jcmd Thread.print`.
- **Virtual tasks are not platform workers.** They do not count in `totalWorkers()` / `activeWorkers()`, do
  not hold a gate permit and do not feed the adaptive controller. They do hold the same consumer quota slot
  as platform work, and they wait in the same bounded queue, so capacity, expiry and overflow apply to them.
- **Lane concurrency can exceed the worker count.** `max-concurrent` is a hard cap on virtual bodies, and a
  relative consumer limit is resolved against platform workers plus those permits. The measured peak body
  count equals the limit — 8 / 32 / 128 bodies at limits 8 / 32 / 128 — while the JVM platform thread count
  stays flat. The real bounds are `max-concurrent`, the resolved consumer limit (a share of that capacity, or
  an absolute count) and the downstream system the tasks block on.
- **`HIGH` and `CRITICAL` never spill.** Only `LOW` and saturated `NORMAL` can use
  the virtual lane.
- **Lane settings are startup-only.** The lane is created with the scheduler; every `lanes.*` key needs a
  restart and the command shows the values the running engine was created with.
- **No automatic retries.** A failed task is reported to the caller and counted. Retrying is a policy
  decision that belongs to the subsystem, which knows whether the work is idempotent.
- **No preemption or per-task timeout.** A running task holds its slot until it returns. Interrupting
  arbitrary user code is unsafe, and a watchdog that kills threads would corrupt plugin state.
- **Cooperative cancellation only.** Queued work is removed immediately; running work is flagged and its
  result discarded. Consumer removal is the exception: running tasks finish and deliver their result, only
  not-started work is cancelled. A body that never checks the flag runs to completion.
- **Queue capacity needs a restart.** The queue allocates its bound at construction; growing it live would
  require a different structure with the same ordering guarantees.
- **Live reload is narrow.** Only the policies of consumers that are already registered change on a running
  engine. `workers.*`, `queue.*`, `scheduling.*`, `metrics.*`, `adaptive.*`, `lanes.*`, `relief.*` and
  `shutdown-grace-seconds` need a restart, and an override for a consumer that has not registered yet is
  only read at startup.
- **`queue.overflow-policy` is a default, not an override.** It applies to the `default` consumer and to
  consumers registered on the fly; `consumers.<id>.overflow-policy` and an explicit `registerConsumer`
  policy take precedence for their ids.
- **Five built-in feature consumers, each registered the first time it has work.** `container-sync` is
  registered by the server on the first tick of the first open menu (vanilla compares every slot of
  every open menu every tick); it runs at most half the execution capacity with a 1024-capture queue,
  `REJECT` and no wait (see [Container slot sync](container-sync.md)). `loot-unpack` registers on the
  first open of a loot container and runs on `LOW` at most half the capacity with a 512-roll queue and
  no wait (see [Loot unpack](loot-unpack.md)). `pathfinding` registers on the first path a mob asks
  for, at thirty percent of the capacity; the shipped section sets `max-queued-tasks: -1`, so only the
  global queue bounds it, while the built-in policy it falls back to without a section bounds it at 256
  (see [Pathfinding](pathfinding.md)). `entity-tracking` registers on the first tracked entity tick:
  four plans at a time, weight 0.5, a 512-plan queue, `REJECT` and a one-second wait (see
  [Entity tracking](entity-tracking.md)). `block-entities` registers on the first relief window that
  plans a hopper cluster: at most a fifth of the capacity, weight 0.5, a 64-plan queue, `REJECT` and no
  expiry (see [Hoppers](block-entities.md)). These five are the only feature subsystems that submit;
  every other id is a plugin's own. `region-relief` is registered by the engine at startup but only
  receives relief submissions.
- **One built-in rental.** The chunk adapter is installed with the first world's chunk system and
  submits the body of every parallel-capable generation stage under `chunk-generation`. The id is
  registered at start from the shipped template section; if an operator removes that section, the
  adapter registers it on the first stage that actually rents a worker. The limit is a consumer limit
  inside the compute pool, not a second processor grant: `chunk-worker` stays the
  deduction of Moonrise's own worker pool, so the same core is never budgeted twice. Area-dependent
  stages, the load path and every refusal stay on Moonrise; see
  [Chunk generation rental](chunk-generation.md).
- **`ai-computation` is a reserved id with nothing behind it.** The template's `chunk-generation` and
  `pathfinding` sections are live policies of built-in consumers; only `ai-computation` is a limit for
  an id a plugin may use. See [Chunk system](chunk-system.md) for why the ordered stream itself does
  not translate to this queue.
- **No metrics exporter.** `/tuff` prints text and `SchedulerMetrics` returns an immutable snapshot;
  there is no Prometheus/OpenMetrics endpoint. Pushing the numbers anywhere is the job of the consumer of
  that API.
- **No percentiles in the public snapshot.** `SchedulerMetrics` exposes averages and longest values, and the
  command prints those. Percentiles are not part of the public API and cannot be shown by `/tuff`; the
  adaptive controller uses them internally for its window.
- **The CPU figure is process-wide.** There is no cheap, honest pool-only CPU measurement on the JVM; a
  made-up number would be worse than `NaN`.
- **Queue and worker gauges are sampled.** They can be one sample interval stale. Counters derived from
  lifecycle events are current.
- **Latency averages are lifetime averages.** `throughputPerSecond` uses the configured window; the wait and
  execution means do not. Restarting resets both.
- **Adaptive concurrency needs automatic worker sizing.** With an explicit `threads`
  value the controller holds and reports `EXPLICIT_WORKER_COUNT`.
- **Failed tasks are not adaptive samples.** Their timing says nothing about capacity.
- **Weights are dispatch order, not CPU shares.** There is no bandwidth reservation and no guarantee of a
  minimum share.
- **Work stealing is a stream scan.** All work already lives in one shared queue, so "stealing" only changes
  how an idle worker picks the next consumer to look at.
- **Per-poll cost grows with the consumer count.** Selection is `O(consumers × log(entries per consumer))`.
  Use a stable consumer id per subsystem, never one per request.
- **Automatic sizing trusts the platform budget.** The engine only applies `Workers.resolveThreadCount`;
  the quality of the number depends on the live region, chunk worker and IO thread counts the thread
  layer's ledger reads, and on the bootstrap calling `applyProcessorBudget(int)`. A direct engine
  construction falls back to `Runtime.availableProcessors()`.
- **Shutdown does not wait for running work forever.** Queued work is cancelled immediately. Running tasks
  get the grace period; when it expires the scheduler terminates and the tasks keep running, with their
  futures completing later.
- **No state survives a restart.** Counters, queues and in-flight work are process-local by design.
