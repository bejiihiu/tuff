# Configuration

The compute scheduler reads `config/tuff.yml` from the server directory. The file is UTF-8, is created from
the bundled template the first time the configuration is loaded, and its `async-compute` section maps
one-to-one onto `ComputeSettings`.

```yaml
async-compute:
  workers: { ... }
  queue: { ... }
  scheduling: { ... }
  consumers: { ... }
  relief: { ... }
  metrics: { ... }
  adaptive: { ... }
  lanes: { ... }
  shutdown-grace-seconds: 5
```

Rules that apply to the whole file:

- A missing key keeps its default. A missing section keeps that section's defaults.
- An unknown key is reported and ignored; it never fails the load.
- A value of the wrong type, or a section that is internally inconsistent, falls back to the default (for
  that key) or to the section's defaults (for the section), with a warning.
- A file that is not valid YAML keeps the previously published settings.
- Nothing in the configuration can stop the server from starting.
- Durations are plain numbers in the unit named by the key; fractions are allowed (`0.5` seconds,
  `250` milliseconds).
- `-1` means "let the scheduler choose" where the key documents it.

Every value in this section is a limit, a window, a threshold or a weight. The engine itself is not
configurable: it starts with the server, collects metrics, steers concurrency with the adaptive controller,
steals work, ages priorities and runs both lanes. The only switch left is `metrics.jfr`, plus the network
consents that do not live in this section (`bstats.plugin-id`, the update checker).

## Reload semantics

`/tuff compute reload` (or `/tuff reload`) re-reads the file through `TuffComputeConfig#reload()`, which
publishes an immutable snapshot and logs every problem. The command prints the same problems under
`problems (N):`.

A live pool adopts very little. The bootstrap compares the previous and the updated effective policy of
every consumer that is **already registered on the engine** and calls
`AsyncComputeScheduler#updateConsumerPolicy` for the ones that differ. Everything else — `workers.*`,
`queue.capacity`, `scheduling.*`, `metrics.*`, `adaptive.*`, `lanes.*`, `relief.*`,
`shutdown-grace-seconds` — is
reported as `takes effect after a restart`. Consumer overrides for ids that are not registered yet are not
applied either: dynamic registration reads the policy from the engine's startup snapshot, so a new consumer
gets its new limits only after a restart. Such an override is not added to the deferred list either.

The loader's `ConfigDiff` marks the same startup-only set (`workers.*`, `queue.capacity`,
`scheduling.*`, `metrics.*`, `adaptive.*`, `lanes.*`, `relief.*`, `shutdown-grace-seconds`,
`allow-dynamic-registration`), so the log line and the command agree. `queue.overflow-policy` and the
policies of already registered consumers are the only keys a reload applies to the running engine.

Reload log lines:

```
Compute configuration loaded from /srv/tuff/config/tuff.yml
Compute configuration reloaded, 3 change(s): async-compute.consumers.default.max-concurrent, ...
These compute settings take effect after a restart: async-compute.scheduling.strategy
Tuff compute: applied new consumer policies to default, chunk-generation
Compute configuration was not reloaded, the scheduler keeps its previous settings
Compute config: async-compute.workers.threads: expected a whole number, got 'many'; using -1
```

## `async-compute.workers`

| Key | Type | Unit | Default | Allowed | Effect | Restart |
| --- | --- | --- | --- | --- | --- | --- |
| `threads` | integer | threads | `-1` | `-1` or `>= 1` | Fixed worker count, or automatic sizing. Must not exceed `max-threads` when both are set | yes |
| `min-threads` | integer | threads | `2` | `>= 1` | Workers kept alive while idle; also the floor of automatic sizing and of the adaptive limit | yes |
| `max-threads` | integer | threads | `-1` | `-1` or `>= min-threads` | Hard ceiling. `-1` resolves to the processor budget, never below `min-threads` | yes |
| `keep-alive-seconds` | number | seconds | `30` | `> 0` | How long an idle worker above the floor waits before it exits | yes |
| `thread-name-prefix` | string | — | `"Tuff Compute Worker"` | non-blank | Thread name prefix, used verbatim in dumps and profilers | yes |

### Automatic sizing

With `threads: -1`, the worker count comes from the processor **budget** the platform grants the pool:

```
workers = clamp(max(min-threads, budget - 1), 1, ceiling)
ceiling = max-threads when set, otherwise max(min-threads, budget)
```

The engine applies exactly this formula (`ComputeSettings.Workers#resolveThreadCount(budget)`) and never
subtracts region, chunk or IO threads itself. The budget is the compute lane's capacity in the thread
layer's ledger, which is built from live pool sizes:

```
usable = max(1, floor(cores * 0.8) - region - chunk - io - reserve - critical)
```

Region, chunk worker and chunk IO are deducted at their live size; the network pool is not deducted at all
(an idle event loop holds no core) and contributes one guaranteed core through the critical reserve; the
virtual lane holds no platform core. When the thread layer did not start, `StandaloneThreadBudget` evaluates
the same planner over the same declared pool set; only a lane that exists solely with a running layer can
make the two numbers differ.

Examples with `min-threads: 2`, `max-threads: -1`:

| Budget | Workers | Ceiling |
| --- | --- | --- |
| 2 | 2 (the floor wins) | 2 |
| 4 | 3 | 4 |
| 8 | 7 | 8 |
| 16 | 15 | 16 |
| 32 | 31 | 32 |

The budget is normally well below the core count, because the regioniser, chunk workers and IO threads have
already been deducted and part of the machine is kept for GC, JIT and the kernel. The server resolves it and
applies it through `AsyncComputeScheduler#applyProcessorBudget(int)`; until that call, an engine uses
`Runtime.availableProcessors()` as the budget. Do not read the table above as "cores"; it is the budget.

With automatic sizing the adaptive controller owns the pool size. It raises the limit when the pool stays
saturated and shrinks it after latency pressure or three idle windows, and the pool follows that limit: one
worker per admitted task, up to the limit, with idle workers above the floor retiring after
`keep-alive-seconds`. An explicit `threads` pins both the worker count and the limit; the controller is
still running, but the pool is fixed, so it has nothing to move.

The server starts the engine before the region scheduler exists, so the first budget is provisional. With an
automatic worker count the pool is created **empty** and spawned once, when the real budget arrives right after
region startup; until then submissions queue. This keeps `peakWorkers` honest: it reports the size the pool was
actually created with, never a provisional number that was resized away a moment later. A fixed `threads`
count is spawned at start, as before.

## `async-compute.queue`

| Key | Type | Unit | Default | Allowed | Effect | Restart |
| --- | --- | --- | --- | --- | --- | --- |
| `capacity` | integer | tasks | `8192` | `>= 1` | Hard bound on all queued (not running) tasks | yes |
| `overflow-policy` | enum | — | `reject` | `reject`, `drop-oldest` | Overflow default for the `default` consumer and for consumers registered on the fly; `consumers.<id>.overflow-policy` overrides it, and an explicit `registerConsumer` policy wins over both | yes |

Capacity protects the heap from a submission burst. It does not slow the submitting thread down: at the
bound the scheduler refuses or evicts, it never blocks. See
[Architecture § Bounded queue](architecture.md#bounded-queue-and-the-three-failure-paths).

## `async-compute.scheduling`

| Key | Type | Unit | Default | Allowed | Effect | Restart |
| --- | --- | --- | --- | --- | --- | --- |
| `strategy` | enum | — | `weighted-fair` | `weighted-fair`, `priority`, `fifo` | How the next task is chosen. See below | yes |
| `aging-interval-millis` | number | ms | `1000` | `> 0` | Wait per aging step | yes |
| `max-aging-boost` | integer | levels | `3` | `>= 1` | Maximum levels a task may gain; capped at `CRITICAL` | yes |
| `idle-wait-millis` | number | ms | `50` | `> 0` | How long an idle worker waits before it rechecks the queue. A submission signals an idle worker directly, so this is not a latency cap | yes |

| Strategy | Behaviour |
| --- | --- |
| `weighted-fair` | Highest effective priority first; ties split between consumers by `fair-share-weight` |
| `priority` | Strictly highest effective priority first. Weights are ignored |
| `fifo` | Submission order only. Priority, aging and weight are ignored. Benchmark baseline |

Two behaviours are not configurable. Every waiting task ages: after `aging-interval-millis` it gains one
effective priority level, up to `max-aging-boost`, so `LOW` work still runs under sustained `NORMAL` load.
And an idle worker that finds no admissible head may scan the consumer streams from a rotating index
instead of waiting for the head of the queue to become runnable. Work stealing is not a second queue — all
tasks live in one shared structure — it only changes how a worker with nothing to claim looks for work.

## `async-compute.consumers`

`consumers` holds the defaults, per-consumer overrides, and the dynamic registration rule. A consumer has no
off switch: it is registered on the engine or it is not, and unregistering one cancels its queued work.

```yaml
consumers:
  allow-dynamic-registration: true
  default:
    ...
  chunk-generation:
    ...
```

| Key | Type | Default | Allowed | Effect | Restart |
| --- | --- | --- | --- | --- | --- |
| `allow-dynamic-registration` | boolean | `true` | `true`/`false` | Submitting under an unknown consumer id registers it on the fly with `consumers.default` (or a matching override). `false` rejects such submissions with `CONSUMER_UNKNOWN` | yes |

### Consumer policy keys

Every consumer section, including `default`, accepts the same keys. A key missing from an override is
inherited from `default`.

| Key | Type | Unit | Default in `default` | Allowed | Effect |
| --- | --- | --- | --- | --- | --- |
| `max-concurrent` | integer or fraction | tasks / capacity share | `-1` | `-1`, `>= 1`, or `(0.0, 1.0]` | Concurrency limit. Whole number = absolute; decimal point = share of the current execution capacity. `-1` = the whole execution capacity |
| `fair-share-weight` | number | ratio | `1.0` | finite `> 0` | Dispatch weight under `weighted-fair`; `2.0` gets about twice the turns of `1.0` |
| `max-queued-tasks` | integer | tasks | `-1` | `-1` or `>= 0` | Per-consumer queue bound. `-1` = only the global capacity applies |
| `overflow-policy` | enum | — | `reject` | `reject`, `drop-oldest` | What happens when this consumer cannot queue more. Applies to both bounds |
| `max-queue-wait-seconds` | number | seconds | `0` | `>= 0` | Queued wait limit; `0` disables expiry |

`max-concurrent` parsing is literal about the decimal point: write `4` for four tasks and `0.25` for a
quarter of the execution capacity. `4.0` is read as a fraction, fails validation, and falls back.

A share is resolved against the **current execution capacity**: platform workers plus
`lanes.virtual.max-concurrent`. It therefore follows adaptive resizing and
includes the lane permits, and it is always at least one task. It is a cap, not a reservation.

An absolute value is exactly that many slots across both lanes and is not capped by the capacity. If the
capacity is smaller, the lanes cannot fill every slot; a larger capacity does not widen the absolute limit.
With 8 workers and `max-concurrent: 64`, the capacity is 72, so `0.5` resolves to 36 and
`absolute(3)` stays 3.

These policy keys are the only configuration a live reload can change, and only for consumers that are
already registered on the running engine. An override for an id that has not registered yet is read from
the engine's startup snapshot, so it needs a restart.

### Shipped consumer sections

The template carries three sections: `chunk-generation` (`0.60`), `pathfinding` (`0.30`) and
`ai-computation` (`0.20`). The first two belong to built-in consumers. The server ships five feature
consumers; each one starts submitting when its subsystem first has work:

| Consumer | Limit | Queue | Overflow | Max wait | First submission |
| --- | --- | --- | --- | --- | --- |
| `container-sync` | `0.5` of the capacity | `1024` | `reject` | none | the first tick of the first open menu |
| `loot-unpack` | `0.5` of the capacity | `512` | `reject` | none | the first open of a loot container |
| `pathfinding` | `0.30` of the capacity | `-1` (template) / `256` (built-in) | `reject` | none | the first path a mob asks for |
| `entity-tracking` | `4` tasks | `512` | `reject` | `1` s | the first tracked entity tick |
| `block-entities` | `0.20` of the capacity | `64` | `reject` | none | the first relief window that plans a hopper cluster |

The chunk adapter adds one more id. The adapter is installed when a world's chunk system is created,
and it is not a feature consumer; it is the generation rental. The `chunk-generation` consumer itself
is registered by the engine at start, because the template carries a section for it; when the section is
removed, the adapter registers the id on the first parallel-capable stage that actually rents a worker,
so `/tuff compute consumers` does not list it before that:

- **`chunk-generation`** - `0.60` of the capacity in the template, `max(1, Moonrise workers)` when the
  section is absent, only the global queue bound, `reject`, no expiry. It bounds how many
  parallel-capable generation stages may rent a compute worker at the same time; a refused
  submission falls back to Moonrise's own queue instead of being lost. See
  [Chunk generation rental](chunk-generation.md).

The `pathfinding` row has two queue bounds on purpose: the shipped section sets
`max-queued-tasks: -1`, which leaves the queue bounded only by the global `queue.capacity`, while the
built-in policy used when the section is absent bounds it at 256. Either way a refused search runs
inline. See [Pathfinding](pathfinding.md).

Only `pathfinding` and `chunk-generation` have sections in the template. The other four feature
consumers run on the built-in policy above. A `consumers.<id>` section for one of them only changes its
policy, and every key it does not set is inherited from `default`; the subsystem is still what registers
it on first use. Because the section is a configured override, though, the engine registers the id at
start and it shows zero counters until that first use.

`ai-computation` is a **reserved limit**, not an integration: nothing on a stock server submits under
that id. The engine registers every configured override at start, so the id appears in
`/tuff compute consumers` with zero counters from the moment the server is up, and a plugin that
chooses it inherits the section. A section nobody uses costs nothing and can be deleted; treat the id
as a limit to copy, rename or remove.

One consumer is registered by the engine itself: **`region-relief`**, the path an overloaded region uses to
shed pure computation. It is always at `NORMAL` priority, only for `GENERAL` and `CUSTOM` tasks, and its
policy comes from `async-compute.relief.consumer` unless a `consumers.region-relief` section overrides it.
See [Region relief](region-relief.md).

## `async-compute.relief`

The relief path is fully documented on [its own page](region-relief.md); this table is the key reference.

| Key | Type | Default | Allowed | Effect | Restart |
| --- | --- | --- | --- | --- | --- |
| `max-in-flight-per-region` | integer | `8` | `>= 1` | Accepted relief requests one region may have outstanding; the next one runs inline | yes |
| `reserved-cores` | integer | `1` | `>= 0` | Worker-equivalents the pool keeps for relief. They are added to the pool's floor (`min-threads + reserved-cores`), so keep-alive retirement and an adaptive shrink cannot take them away; capped by `max-threads` | yes |
| `consumer.max-concurrent` | integer or fraction | `0.25` | `-1`, `>= 1`, or `(0.0, 1.0]` | Relief share of the execution capacity | yes |
| `consumer.fair-share-weight` | number | `0.5` | finite `> 0` | Dispatch weight against other consumers | yes |
| `consumer.max-queued-tasks` | integer | `64` | `-1` or `>= 0` | Relief queue bound | yes |
| `consumer.overflow-policy` | enum | `reject` | `reject`, `drop-oldest` | Overflow behaviour. `reject` is the only sensible value: a stale relief result is worthless | yes |
| `consumer.max-queue-wait-seconds` | number | `2` | `>= 0` | Accepted relief work that waits longer is cancelled and rerun inline | yes |
| `trigger.overrun-millis` | integer | `40` | `>= 1` | Body duration, or start lag past the deadline, that counts as an overrun | yes |
| `trigger.enter-overruns` | integer | `3` | `>= 1` | Consecutive overrun bodies that open a window | yes |
| `trigger.exit-calm-ticks` | integer | `6` | `>= 1` | Consecutive calm bodies that close an open window | yes |
| `trigger.cooldown-seconds` | number | `30` | `>= 0` | Time a region must stay calm after a close before the next window | yes |
| `trigger.max-windows` | integer | `4` | `>= 1` | Windows one region may open inside one rate window | yes |
| `trigger.rate-window-seconds` | number | `300` | `> 0` | Length of the per-region rate window | yes |
| `trigger.stale-after-seconds` | number | `10` | `> 0` | Silence after which a region's trigger state is forgotten; an open window is counted as abandoned | yes |

## `async-compute.metrics`

| Key | Type | Unit | Default | Allowed | Effect | Restart |
| --- | --- | --- | --- | --- | --- | --- |
| `jfr` | boolean | — | `false` | `true`/`false` | Emit `tuff.compute.*` JFR events. Costs one field read per submission and per execution | yes |
| `throughput-window-seconds` | number | seconds | `10` | `> 0` | Window for `throughputPerSecond()`. Queue-wait and execution averages are lifetime averages, not windowed | yes |
| `sample-interval-seconds` | number | seconds | `1` | `> 0` | Gauge sampling interval, and the base for the janitor tick (clamped to 10–100 ms), which sets expiry precision | yes |

Counters, gauges and histograms are always collected: a disabled metrics collector is not a state the engine
has. The CPU estimate behind `cpuUtilization()` also always runs, and it is the **process** CPU load, not pool
utilisation — tick threads, GC and JIT are included. `adaptive` uses the same probe for its CPU guard.

## `async-compute.adaptive`

| Key | Type | Default | Allowed | Effect | Restart |
| --- | --- | --- | --- | --- | --- |
| `min-concurrency` | integer | `1` | `>= 1` | Floor, raised to at least `min-threads` | yes |
| `max-concurrency` | integer | `-1` | `-1` or `>= min-concurrency` | Ceiling, capped by the worker ceiling. `-1` = worker ceiling | yes |
| `sample-window-seconds` | number | `5` | `> 0` | Aggregation window; the decision interval is `max(window, 1 s)` | yes |
| `min-samples` | integer | `20` | `>= 1` | Finished tasks needed in a window before the limit may move (an entirely idle pool is the exception) | yes |
| `increase-step` | number | `0.1` | `(0.0, 1.0]` | Additive growth: `round(limit * step)`, clamped to 1–4 workers | yes |
| `decrease-factor` | number | `0.5` | `(0.0, 1.0)` | Multiplicative shrink: `ceil(limit * (1 - factor))`, at least one slot | yes |
| `target-utilization` | number | `0.9` | `(0.0, 1.0]` | Estimated utilisation required before growth | yes |

The controller always steers and is the only writer of the pool size. It only moves a pool sized
automatically (`threads: -1`); an explicit worker count pins the pool, and the numbers below then have no
effect. The controller treats failed tasks as non-samples, never grows when process CPU is at or above 90%,
and shrinks on latency pressure or after three idle windows. Full decision logic is in
[Architecture § Autoscaling](architecture.md#autoscaling).

## `async-compute.lanes.virtual`

The platform lane is the worker pool configured under `workers`. This section configures the virtual lane,
which always exists: it runs `LOW` work and lets saturated `NORMAL` work spill onto it. Every key here is
engine wiring and needs a restart; `/tuff` prints the values the running engine was created with.

| Key | Type | Unit | Default | Allowed | Effect |
| --- | --- | --- | --- | --- | --- |
| `max-concurrent` | integer | tasks | `64` | `>= 1` | Hard limit of virtual tasks executing at the same time, independent of the worker count. Not a CPU reservation |
| `spill-wait-millis` | number | ms | `50` | `>= 0` | How long the oldest queued `NORMAL` task must have waited before `NORMAL` work is eligible to spill. `0` makes any queued `NORMAL` task eligible as soon as the platform lane is saturated |
| `spill-queue-depth` | integer | tasks | `64` | `>= 0` | `NORMAL` queue depth at which spill becomes eligible regardless of the wait. `0` disables the depth trigger, leaving `spill-wait-millis` as the only condition |

Spill requires the platform lane to be saturated (`activeWorkers >= concurrencyLimit`) and at least one
`NORMAL` task queued. The depth and wait triggers are OR-ed. `max-concurrent` bounds running virtual tasks,
not queued ones: when every permit is held, tasks wait in the same bounded queue, so capacity, expiry and
overflow policy still apply. `LOW` never moves to the platform workers. `NORMAL` spill is additional
eligibility, not a move: the platform mask still includes `NORMAL`, so a spilled task can be claimed by
whichever lane gets to it first. `HIGH` and `CRITICAL` never spill.

The lane never changes the platform pool size, the processor budget or adaptive concurrency, and virtual
threads add no CPU parallelism. Consumer quotas are shared: a running virtual task holds a consumer slot and
counts towards that consumer's resolved limit. Because a relative limit is resolved against platform workers
plus these lane permits, one consumer can fill up to `max-concurrent` virtual slots while platform work
continues; `absolute(N)` and `max-concurrent` still bound it. The lane cannot be used to bypass a policy.

## `async-compute.shutdown-grace-seconds`

| Key | Type | Unit | Default | Allowed | Effect |
| --- | --- | --- | --- | --- | --- |
| `shutdown-grace-seconds` | number | seconds | `5` | `>= 0` | How long running tasks are given to finish. Queued work is cancelled immediately; when the grace period expires the scheduler terminates anyway, without interrupting running tasks, and their futures complete later |

The `ComputeSettings` record default is 30 seconds; the server file ships 5 because the world save runs
right after the pool stops and `/restart` gives the whole shutdown about ten seconds. The bootstrap waits
at most `min(grace + 1 s, 5 s)` for `TERMINATED`, so a large value here cannot stall the restart past that
budget. Running tasks are never interrupted, so this value does not kill anything. The
running engine keeps the value it started with, so a change applies on the next restart.

## Reading validation errors

Every problem becomes one WARN line prefixed with `Compute config:` and is also available through
`TuffComputeConfig#problems()`. Shapes you will see:

| Message | Meaning | Fix |
| --- | --- | --- |
| `async-compute: section is missing, using defaults` | The section is absent or empty | Re-create it from the template |
| `async-compute.surprise: unknown key, ignored` | Typo or a key from a newer/older version | Remove it or correct the spelling |
| `async-compute.workers.threads: expected a whole number, got 'many'; using -1` | Wrong type | Write an integer |
| `async-compute.queue.overflow-policy: expected reject or drop-oldest, got 'drop'; using reject` | Unknown enum value | Use one of the documented values |
| `async-compute.consumers.default.max-concurrent: a share must be in (0.0, 1.0], got 4.0; using 1.0` | Wrote `4.0` | Write `4` for an absolute count |
| `async-compute.workers: rejected (threads must not exceed maxThreads, got 8 > 4), using defaults` | Inconsistent section | Fix the values; the whole section fell back |
| `async-compute.scheduling.aging-interval-millis: must be positive, got 0.0; using 1000` | Zero duration | Use a positive number |
| `async-compute.lanes.virtual.max-concurrent: must be at least 1, got 0; using 64` | Invalid lane limit | Use a positive count |
| `async-compute.lanes.virtual.spill-wait-millis: must not be negative, got -5.0; using 50` | Negative duration | Use `0` or a positive number |
| `async-compute.lanes.virtual.spill-queue-depth: must not be negative, got -1; using 64` | Negative depth | Use `0` to disable the depth trigger |
| `config/tuff.yml: is not valid YAML (...), keeping the previous settings` | Parse failure | Fix the YAML; the old snapshot stays live |

A rejected section is replaced as a whole, so one bad key can reset its siblings. Read the warning, fix the
key, and reload (consumer policies) or restart (everything else).

## Presets

Only the keys that differ from the defaults are shown.

### Small server (4–8 cores, a few plugins)

```yaml
async-compute:
  workers:
    threads: -1
    min-threads: 1
    max-threads: 2
    keep-alive-seconds: 30
  queue:
    capacity: 2048
  consumers:
    default:
      max-queued-tasks: 512
```

With a small budget automatic sizing lands on one worker (the floor), and the ceiling of two keeps growth
from taking a processor the regioniser needs.

### Large server (32+ cores, several plugin consumers)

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
    aging-interval-millis: 1000
    max-aging-boost: 3
  consumers:
    chunk-generation:
      max-concurrent: 0.50
      fair-share-weight: 2.0
    pathfinding:
      max-concurrent: 0.25
      fair-share-weight: 1.0
  metrics:
    throughput-window-seconds: 30
    jfr: true
  adaptive:
    min-concurrency: 4
    max-concurrency: 24
    target-utilization: 0.85
```

`max-threads` caps growth independently of the budget, and adaptive growth is bounded by it. The weights
only matter while both consumers have queued work. `chunk-generation` and `pathfinding` are both built-in
here: the first bounds rented generation stages, the second bounds path searches.

### Background-only pool (fixed size, work is disposable)

```yaml
async-compute:
  workers:
    threads: 4
    min-threads: 4
    max-threads: 4
  scheduling:
    strategy: priority
    aging-interval-millis: 2000
    max-aging-boost: 2
  consumers:
    default:
      max-concurrent: 2
      max-queued-tasks: 256
      overflow-policy: drop-oldest
      max-queue-wait-seconds: 15
```

Every consumer inherits the policy, so stale work is replaced instead of piling up. An explicit `threads`
value pins the pool, so the adaptive controller has nothing to resize and the whole `adaptive` section has no
effect.
