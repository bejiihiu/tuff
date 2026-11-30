# Tuning

There is no universal configuration. The compute engine shares cores with the region tick threads, the chunk
system and the IO threads, and it has two lanes with different jobs. Tune against the budget the server
actually has, not against the core count on the box.

Start from [Configuration](configuration.md) for the key reference and [Operations § Command](operations.md#command)
for the live numbers. Change one value at a time and keep a baseline.

## The two knobs that matter first

### Platform workers

The platform lane is the CPU pool. `workers.threads: -1` sizes it from the processor budget the thread
layer's ledger hands the pool after its own threads exist. A fixed `threads` value is sized once, at startup,
against the provisional startup budget (the same ledger with no deductions yet) and is then left alone; the
live region, chunk and IO deduction is only applied to automatic sizing.

- Leave `threads: -1` unless you have measured a problem. The budget is already net of the live region
  tick threads, chunk workers, chunk IO threads and the configured reserve. The network pool is not
  subtracted as a thread deduction, because an idle event loop holds no core, but its declared guarantee
  of one core sits inside the critical reserve that the shared remainder can never take.
- `max-threads` is the hard ceiling for growth and for adaptive concurrency. With `threads: -1` the count
  starts at `budget - 1`, so a ceiling above the budget never binds; leaving it at `-1` makes the budget
  the ceiling. Set it below the budget when tick time must be protected from compute bursts.
- `min-threads` is the idle floor. The default of `2` is why an idle server shows two workers; that is
  normal, not a leak. It is absolute: a budget smaller than the floor still runs the floor, so lower it
  to `1` on a machine whose budget is one core.
- A fixed `threads` is the oversubscription knob, not a cap. The server logs
  `fixed worker count N, the server processor budget is not applied`, because a pinned count skips
  `applyRegionBudget`; the live region/chunk/IO deduction never reaches it. With `max-threads: -1` the
  startup budget is its ceiling; an explicit `max-threads` at least as large as `threads` lets the
  pinned count through. Use one only when you have measured the machine.
- More workers than the budget do not add throughput; they add context switches for the tick threads.
- `scheduling.idle-wait-millis` is not a latency cap: a submission signals an idle worker. Leave it at the
  default unless you are measuring idle recheck behaviour; lowering it only adds wake-ups.

### Virtual lane

The virtual lane is for blocking and IO-bound work, and as a deadlock breaker. It has no CPU parallelism:
a CPU-bound task on the lane competes with the platform workers for the same cores.

- Size `lanes.virtual.max-concurrent` to the downstream limit (database pool, HTTP connection pool, file
  handles), not to the CPU count. The default `64` is a starting point, not a ceiling: on blocking work the
  lane keeps scaling with the limit until the downstream system or the consumer quota caps it.
- Keep CPU-bound work on `NORMAL`/`HIGH` and keep the spill triggers high (`spill-wait-millis`,
  `spill-queue-depth`) if `NORMAL` is CPU-heavy: the lane is a valve for saturated blocking work, and a
  CPU-bound backlog that does spill only competes with itself.
- Use `LOW` for work that may wait and may block (prefetch, cache warm-up, webhooks). Do not use `LOW` for a
  CPU render or a structure search.
- The lane shares consumer quotas with the platform workers: a virtual task holds a consumer slot. A
  relative limit is resolved against platform workers **plus** `max-concurrent`, so one consumer can keep
  up to `max-concurrent` blocking tasks on the lane while platform work continues on the workers.
  `absolute(N)` is exactly `N` across both lanes, and `max-concurrent` is a hard cap on virtual bodies.

Measured expectations on the test machine (1 ms `Thread.sleep` body, eight platform workers): blocking
throughput rises with the lane limit — **3 404 / 13 030 / 44 976 ops/s at `max-concurrent` 8 / 32 / 128**,
against 3 730 ops/s for the eight-worker platform pool. At equal concurrency the lane matches the pool
(3.4k against 3.7k), and above the worker count it keeps going instead of stopping. The limit is real
capacity, not free: at 128 the run reached about three quarters of the `128 / 2.13 ms` ceiling, and a real
deployment stops at the downstream system. For CPU work virtual threads add no parallelism and the lane is
about **2.0x slower** than the platform pool at equal concurrency (57 k against 113 k ops/s).
See [Benchmarks § Execution lanes](benchmarks.md#execution-lanes).

## Relief and tick pressure

Two mechanisms sit between the compute pool and the region threads. Neither is a mode and neither has a
key that turns it off; they are on for the life of the server, and the keys only shape how they react.

**Tick pressure** is the controller that gives cores back while regions lag. It runs once per sampler
pass and moves the pool's processor budget; the pool is resized through the same single writer the startup
budget uses, so the workers, the gate and the consumer capacity follow together.

- Entering needs a lagging share of regions at or above
  `thread-management.async-compute.tick-pressure.enter-lag-fraction`
  (below 18 TPS), or the slowest region below `enter-min-tps`. Leaving needs no lagging region and the
  slowest one at or above `exit-min-tps`; the band between the two moves nothing.
- A change is a ramp: at most `step-cores` per decision, no more often than `cooldown-seconds`, and at
  most `max-reserve-cores` in total. Cores come back only after `exit-windows` consecutive calm samples.
- The pool never drops below `min-threads` plus the relief reserve. With automatic sizing the budget floor
  is `min-threads + reserved-cores + 1` processors, because a budget of `N` resolves to `N-1` workers; the
  extra unit is what makes the reserve show up as a worker. A pool already at that floor cannot yield, and
  the controller reports the reason instead of pretending.
- A fixed `workers.threads` ignores the processor budget entirely, so tick pressure cannot shrink it. The
  reserve is then an informational number, not capacity the pool keeps.
- The reserve is applied only while the thread layer manages the pool. A pool the layer only observes logs
  that the reserve is not applied; if the layer did not start at all, the engine keeps its own threads and
  budget and nothing resizes it.

**Region relief** is the offload path for a region that is behind. It is not a switch and has no off
state: the path is part of the engine, and any subsystem (or a plugin through the relief API) may submit
one pure computation to the `region-relief` consumer, whose result is applied back on the owning region
thread.

- The default policy is a quarter of the execution capacity, at most 64 queued requests, `REJECT`
  overflow and a two second queue wait: relief work is only useful while it is fresh.
- The inline path is a **failure** path, not a configured mode. A request runs on the region thread
  instead when the engine is not running, the region is already at `max-in-flight-per-region`, or the
  submission is refused because the pool is saturated or the queue is full; an accepted request that
  expires in the queue is rerun inline as well and counted in both `expired` and `inline fallbacks`.
  A stale result and a dead region are discarded, not rerun inline, and a submission from a thread that
  does not own the region is rejected with an exception.
- `async-compute.relief.reserved-cores` (default `1`) is what tick pressure may not take, so the relief
  consumer has somewhere to run even while regions lag. With automatic sizing, raising it raises the
  pool's budget floor by the same amount.
- The automatic trigger opens a window after consecutive overruns. One work unit ships: `block-entities`
  plans hopper clusters while the window is open, so on a stock server the relief counters move only on a
  region that actually overruns and only while a window is open. Other subsystems still need a unit of
  their own; a high `inlineFallbacks` share means the consumer policy or the queue wait is too tight, not
  that relief is off.

Sizing consequence: on a two- or four-core box the budget often sits at the floor, so tick pressure has
nothing to yield and relief has only the floor to run on. Protect the tick thread with `min-threads` and
the lane, not with a reserve the machine does not have.

## Presets

Only the keys a preset changes are shown; where a shipped default is repeated it is there for
readability and can be omitted. Consumer ids such as `my-plugin` are placeholders: replace them with the
ids your plugins use. The server registers five built-in feature consumers on its own - `container-sync`
(half the capacity, a 1024-capture queue, no wait), `loot-unpack` (half the capacity, a 512-roll queue, no
wait), `pathfinding` (thirty percent, queue shape from its template section), `entity-tracking` (four plans
at a time, a 512-plan queue, a one-second wait) and `block-entities` (a fifth of the capacity, a 64-plan
queue, no expiry, only inside a relief window) - so a `consumers.<id>` section for one of those changes
its policy. Only `pathfinding` has a section in the shipped template; the other four run on
their built-in policy until a section is added. The chunk adapter also uses `chunk-generation` as the live
policy for rented generation stages: the adapter is installed with the first world's chunk system, and the
consumer id is registered at start from the template section (without a section, on the first stage that
actually rents a worker).
A `max-threads` ceiling above the budget never binds while `threads: -1`; keep it at the budget as a guard.
Only a fixed `threads` can go above the live budget, and it does so by skipping the live budget entirely. Any
`lanes.*` change needs a restart; consumer policies are the only keys a reload applies to an already
registered consumer, together with `queue.overflow-policy` where it feeds them.

### Small VPS or home server (2–4 cores)

The budget is one processor on this size: `floor(cores × 0.8)` minus the one tick thread and the reserve
leaves nothing, and the result floors at one. Protect the tick thread and let IO work use the lane.

```yaml
async-compute:
  workers:
    threads: -1
    min-threads: 1
    max-threads: 2
    keep-alive-seconds: 30
  queue:
    capacity: 1024
    overflow-policy: reject
  lanes:
    virtual:
      max-concurrent: 16
      spill-wait-millis: 100
      spill-queue-depth: 32
  consumers:
    default:
      max-queued-tasks: 256
      max-queue-wait-seconds: 30
```

### Medium SMP (8–12 cores)

Normal server load: a few plugins, some background computation, a little IO. On this size the
processor budget is usually one to four cores, so the two-worker floor is often the real pool size and
the ceiling matters only at the upper end.

```yaml
async-compute:
  workers:
    threads: -1
    min-threads: 2
    max-threads: 4
    keep-alive-seconds: 30
  queue:
    capacity: 4096
    overflow-policy: reject
  scheduling:
    aging-interval-millis: 1000
    max-aging-boost: 3
  lanes:
    virtual:
      max-concurrent: 32
      spill-wait-millis: 50
      spill-queue-depth: 64
  consumers:
    default:
      max-queued-tasks: 512
      max-queue-wait-seconds: 60
```

### Large dedicated server (32+ cores)

CPU headroom exists, but the budget still excludes region, chunk and IO threads. Keep the ceiling explicit
and let adaptive concurrency find the live limit.

```yaml
async-compute:
  workers:
    threads: -1
    min-threads: 4
    max-threads: 24
    keep-alive-seconds: 60
  queue:
    capacity: 16384
  scheduling:
    strategy: weighted-fair
  lanes:
    virtual:
      max-concurrent: 128
      spill-wait-millis: 25
      spill-queue-depth: 128
  adaptive:
    min-concurrency: 4
    max-concurrency: 24
    target-utilization: 0.9
  metrics:
    jfr: true
```

`max-concurrency` equal to `max-threads` keeps the controller from growing past the ceiling the
administrator chose. Neither key raises the automatic worker count above the budget: with `threads: -1`
the count is `max(min-threads, budget - 1)`, and `max-threads` only lowers it. `/tuff` shows the live
count and the startup settings, including whether the processor budget was applied.

### Skyblock or mini-games (many regions, short ticks)

Regions are the latency-critical part. Keep the platform pool small and predictable, and let genuinely
blocking work wait on the lane.

```yaml
async-compute:
  workers:
    threads: -1
    min-threads: 2
    max-threads: 6
    keep-alive-seconds: 30
  queue:
    capacity: 4096
  scheduling:
    aging-interval-millis: 500
    max-aging-boost: 3
  lanes:
    virtual:
      max-concurrent: 64
      spill-wait-millis: 25
      spill-queue-depth: 32
  consumers:
    default:
      max-queued-tasks: 256
      max-queue-wait-seconds: 10
```

Short `max-queue-wait-seconds` drops stale work instead of letting it run after the player left. Keep
`overflow-policy: reject` unless the work is disposable; `DROP_OLDEST` silently cancels queued tasks of that
consumer.

### Pre-generated world vs generation on the fly

The budget is computed from the threads the region, chunk and IO pools hold, not from how busy they are,
so pre-generating does not enlarge the compute budget by itself. It does free CPU time, which is what you
can spend on the pool.

- **Pre-generated:** the large-server preset above is a safe starting point. `max-threads` can sit at the
  budget ceiling and the adaptive controller can find the live limit.
- **Generating on the fly:** the compute budget is shared with chunk generation - parallel-capable generation
  stages rent workers from this pool under `consumers.chunk-generation`. Keep `max-threads` at or below the
  budget, keep that section bounded (an absolute number is easier to reason about than a share), and put
  speculative prefetch on `LOW` (virtual lane) with spill triggers loose enough that only old work escapes.
  Use a shorter `max-queue-wait-seconds` (30–60) for plugin requests so stale ones do not run after the
  player moved; a rented generation stage never expires - a refused one falls back to Moonrise's queue.

### Heavy plugins, webhooks and database access

IO-bound work belongs on the virtual lane; CPU work must not follow it.

```yaml
async-compute:
  workers:
    threads: -1
    min-threads: 2
    max-threads: 12
  lanes:
    virtual:
      max-concurrent: 16
      spill-wait-millis: 100
      spill-queue-depth: 0
  consumers:
    my-plugin:
      max-concurrent: 8
      max-queued-tasks: 256
      overflow-policy: reject
      max-queue-wait-seconds: 30
```

Size `max-concurrent` to the database or HTTP pool, not to CPU. `spill-queue-depth: 0` disables the depth
trigger, so only age (`spill-wait-millis`) opens spill; the lane carries `LOW` work and old `NORMAL` work.
Per-consumer quotas keep one plugin from filling the shared queue.

### Maps, rendering and structure search (32+ cores)

These are CPU-bound. Keep them on the platform lane and raise the spill triggers, so virtual threads do not
pick the work up.

```yaml
async-compute:
  workers:
    threads: -1
    min-threads: 4
    max-threads: 32
    keep-alive-seconds: 60
  queue:
    capacity: 8192
  scheduling:
    strategy: weighted-fair
  lanes:
    virtual:
      max-concurrent: 32
      spill-wait-millis: 250
      spill-queue-depth: 0
  adaptive:
    min-concurrency: 4
    max-concurrency: 32
  metrics:
    jfr: true
```

Use `NORMAL` (or `HIGH` for work that gates a region) for render and search tasks. `LOW` is for work that
may wait; if it is CPU-bound, `LOW` sends it to virtual threads and makes tick jitter worse.

## Match the lane to the work

| Work | Priority | Lane | What to size |
| --- | --- | --- | --- |
| Blocking IO: HTTP, database, disk, plugin APIs that wait | `LOW` | virtual | `lanes.virtual.max-concurrent` to the downstream pool; `spill-wait-millis` low if `NORMAL` IO also needs the lane |
| CPU compute: rendering, pathfinding, structure search, serialisation | `NORMAL` (or `HIGH` when it gates a region) | platform | `workers.max-threads`/`threads` against the budget; raise `spill-wait-millis` and `spill-queue-depth` |
| Bursty work: login waves, world events | `NORMAL` | platform, spill as an escape hatch for blocking bursts | `queue.capacity`, per-consumer `max-queued-tasks`, `max-queue-wait-seconds`, modest spill depth |
| Latency-critical: a player is waiting now | `CRITICAL`/`HIGH` | platform, never spill | `min-threads` high enough for the expected concurrency; do not rely on the lane |
| Disposable cache warm-up, speculative prefetch | `LOW` | virtual | `max-concurrent` and `max-queue-wait-seconds`; rejects or expiry are acceptable |

`CRITICAL` is not a capacity reservation. A flood of `CRITICAL` work degrades scheduling into FIFO; use it
only when a person is actually waiting.

## Spill thresholds

Spill is the `NORMAL` escape hatch, opened only while the platform lane is saturated. It uses two OR-ed
triggers: the queue depth (`spill-queue-depth`) and the age of the oldest queued `NORMAL` task
(`spill-wait-millis`).

On blocking `NORMAL` work it is a working fuse and an accelerator, not a last resort. With eight workers,
`max-concurrent: 64`, `spill-wait-millis: 5` and `spill-queue-depth: 32`, a saturated single-consumer pool
spilled **21 000–27 000 of ~32 000 tasks per iteration (~85%)**, and throughput went from 3 590 to
26 672 ops/s (7.4x) while queue wait p50 dropped from 105–113 ms to 12.2 ms. The mechanism: the consumer
quota counts lane permits, so the pump can claim `NORMAL` work the platform pool is queued behind.

Treat those numbers as the shape, not as a promise. Spill is capped by `max-concurrent` and by the system the
tasks block on, and it only helps because the tasks block. A CPU-bound `NORMAL` backlog gains nothing from
virtual threads — same cores, extra hand-off — so raise the triggers for CPU-heavy consumers. Under a
very deep backlog, expect the spilled work to wait in the lane for a permit like any other queue.

| Workload | `spill-wait-millis` | `spill-queue-depth` | Why |
| --- | --- | --- | --- |
| CPU-bound `NORMAL` | 250+ | 0 (age only) | Virtual threads would compete for the same cores, so only a very old task escapes |
| Mixed, CPU mostly | 100–250 | 0 or 64+ | Only a long tail spills; normal work stays on workers |
| Mixed, IO mostly | 10–50 | 32–64 | Blocking work escapes saturation quickly |
| Bursty, short spikes | 50–100 | 64–128 | Depth trigger handles the spike, age handles the slow tail |

There is no switch that removes `NORMAL` spill: eligibility is the age and depth triggers only, so a
CPU-bound backlog spills when it is genuinely old or deep. `spill-queue-depth: 0` removes the depth trigger,
not spill: age still opens it. `HIGH` and `CRITICAL` never spill regardless of these values.

## Symptom → what to change

| Symptom | Likely cause | First change |
| --- | --- | --- |
| Queue wait grows, tick times stay healthy | Platform pool is the bottleneck | Raise `workers.max-threads` if the budget allows; otherwise reduce offered work or per-consumer limits |
| MSPT grows together with the queue | Compute is competing with region threads | Lower `workers.max-threads`/`threads`, check that the budget is applied, and check that CPU-bound work is not on the virtual lane |
| `virtual running == limit`, `queued` grows | The lane, not the CPU, is the bottleneck | Raise `max-concurrent` only for blocking work and only if the downstream can take it; otherwise shorten `max-queue-wait-seconds` or shed |
| `spilled` climbs while `NORMAL` is CPU-bound | CPU work is being picked up by virtual threads | Add platform capacity and raise the spill triggers; virtual threads add no CPU |
| Many `rejected` | Queue capacity or a per-consumer bound is exhausted | Raise `queue.capacity` carefully (heap), raise `max-queued-tasks` for that consumer, or apply backpressure at the producer |
| Many `expired` | Work waits longer than `max-queue-wait-seconds` | Raise the wait limit or reduce production; check whether the lane or a consumer quota is the bottleneck |
| `virtual` counters stay at zero on a busy server | No `LOW` work and no spill condition | Expected for CPU-only loads; check the spill keys if IO work exists |
| Exactly two workers in idle | `min-threads: 2` | Normal; not a leak |
| One consumer at `active / limit` while queue grows | Its own `consumers.<id>.max-concurrent` caps it, and virtual tasks also hold those slots | Raise that consumer's limit or split the work across consumer ids |
| An empty `LOW` task costs ~0.06–0.1 ms even on an idle lane | Virtual thread launch and pump hand-off | Expected; keep latency-critical work on the platform lane and CPU work off the virtual lane |

## Anti-patterns

- **`threads` = logical CPU count.** Region, chunk and IO threads already own part of the machine. Use the
  budget (`threads: -1`) or a value below it.
- **Huge `max-concurrent` "just in case".** Virtual threads do not add CPU. A large limit for CPU-bound work
  increases contention; a large limit for blocking work overwhelms the database or HTTP pool.
- **Using `LOW` for CPU work.** `LOW` is routed to the virtual lane and will compete with tick threads.
- **Expecting a switch for the lane.** `LOW` always runs on the lane and saturated `NORMAL` work may spill;
  the only controls are `max-concurrent` and the two spill triggers.
- **Leaving the spill triggers tight for CPU-bound `NORMAL` work.** The spill is a capacity valve for
  blocking work, not a second CPU pool; an old or deep CPU backlog can still take it.
- **`DROP_OLDEST` where losing work is not acceptable.** It cancels the oldest queued task of that consumer;
  use `REJECT` and backpressure instead.
- **Removing the bounded queue by setting an enormous capacity.** Capacity protects the heap; a queue of
  millions of tasks is an outage waiting to happen.
- **Ignoring shared quotas.** Virtual tasks hold consumer slots, so a lane that fills a consumer's share
  leaves fewer slots for that consumer's platform work.
- **Expecting virtual threads in a thread dump.** Use `/tuff` and the lane metrics.

## Verifying a configuration

1. Restart after changing `workers.*`, `queue.*`, `scheduling.*`, `metrics.*`, `adaptive.*` or `lanes.*`.
   Only consumer policies (and `queue.overflow-policy` where it feeds them) reach an already registered
   consumer on a reload; `/tuff compute reload` prints the deferred keys.
2. Apply representative load, not an idle server. Run `/tuff` several times and look at the lane line, queue
   depth, rejects, expired tasks, queue wait and throughput.
3. `/tuff compute consumers` to see which consumer is at its `active / limit` or queue bound.
4. Enable `metrics.jfr` and record a short window: `TaskRejected` and `TaskQueueExpired` explain failures,
   `VirtualTask` shows what landed on the lane, `AdaptiveDecision` explains why the platform limit moved.
5. Compare tick time (MSPT/TPS) with and without the load. A pool that looks busy but leaves ticks healthy
   is usually sized correctly; a pool that improves throughput while MSPT rises is too large or is running
   CPU work on the virtual lane.
6. For absolute cost expectations, see [Benchmarks](benchmarks.md). They describe the per-task wrapper and
   scaling on one machine; they are not a capacity plan for your server.
