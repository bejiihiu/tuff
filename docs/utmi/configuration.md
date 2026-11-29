# Configuration

The thread layer reads one section, `thread-management`, from `config/tuff.yml`. The file ships as a
template with comments; a missing file is not an error (the section is read before the compute engine
writes the template on first boot) and the shipped defaults are used with one log line saying so.

The section describes limits. The layer itself has no switch: the manager is assembled, the pools are
registered, the region bridge is bound and metrics are collected on every start.

```yaml
thread-management:
  resources:
    reserve-cores: 1
    max-concurrent-tasks: -1
  region-execution:
    threads: -1
    metrics:
      jfr: false
    kairos:
      max-threads: -1
      keep-alive-seconds: 30
      spawn-rate-per-second: 10
      catch-up:
        cap-ticks: 4
        budget-millis: 50
      steal:
        threshold-millis: 3
      affinity:
        local-queue-size: 256
      lease:
        timeout-seconds: 0
      metrics:
        jfr: false
      idle-work:
        slice-millis: 1
        max-added-lag-millis: 5
        max-share-percent: 25
  async-compute:
    tick-pressure:
      enter-lag-fraction: 0.25
      enter-min-tps: 19.0
      exit-min-tps: 19.5
      exit-windows: 3
      cooldown-seconds: 5
      max-reserve-cores: 2
      step-cores: 1
  metrics:
    per-pool: true
    per-thread: true
```

## How the section is read

- **Whole section, once, at startup.** The runtime bakes its pool set and its sampling policy in at
  `start()`. Every key of this section is restart-only and `/tuff reload` lists changed keys as "takes
  effect after a restart"; nothing here is applied to a live manager. The sampler reads its policy object
  on every pass, but that object is built once from this section, so `metrics.per-pool` and
  `metrics.per-thread` are fixed for the lifetime of the manager and flipping them needs a restart.
- **Unknown keys are reported and ignored**, one console line each. A key that cannot be read keeps
  its default and reports the reason.
- **Validation is per section.** A section whose values contradict each other (a negative reserve, an
  inverted hysteresis band) is rejected as a whole and replaced by its defaults, with one problem line
  naming the section. Half a section never survives silently.
- **`-1` means "let the owner decide"**, and the owner is the server or Folia, not UTMI. Zero is only
  legal where the comment says so.

## Keys

| Key | Type | Default | Reload | What it does |
| --- | --- | --- | --- | --- |
| `resources.reserve-cores` | integer, ≥ 0 | `1` | restart | Processors never handed to managed pools, kept for GC, JIT, the kernel and unexpected work. The budget floors the effective reserve at one core; zero is legal but risky on small machines |
| `resources.max-concurrent-tasks` | integer, `-1` or ≥ 1 | `-1` | restart | Global cap on concurrently leased tasks across pools. The compute engine takes one unit for every started task, platform and virtual lane alike, so the cap really bounds it; critical pools (`region-execution`, `network`) bypass it by policy, and `-1` disables the cap and leaves only per-pool permits |
| `region-execution.threads` | integer, `-1` or ≥ 1 | `-1` | restart | Fallback tick thread count for the budget deduction while the region scheduler cannot report one. The ledger normally deducts the live count the scheduler exposes, and `-1` means "ask the scheduler", not zero. It is **not** the number Folia runs and not the fund's floor: Folia reads `threaded-regions.threads` from `paper-global.yml` (or its own auto formula), and the Kairos fund takes its floor from that same started count |
| `region-execution.metrics.jfr` | boolean | `false` | restart | Record every executed region tick body as `tuff.scheduler.Tick`, whatever scheduler runs it. Off costs one volatile read per tick; the event is one per tick per region plus the global tick, so turn it on for a measurement run |
| `region-execution.kairos.max-threads` | integer, `-1` or ≥ 1 | `-1` | restart | Ceiling of the fund. `-1` uses the thread layer's budget while it runs, otherwise Folia's `floor(cores × 0.8)` rule. An explicit value always wins |
| `region-execution.kairos.keep-alive-seconds` | integer, ≥ 1 | `30` | restart | How long a runner must sit idle above the floor before it may be retired |
| `region-execution.kairos.spawn-rate-per-second` | integer, ≥ 1 | `10` | restart | How many new tick threads the supervisor may start per second |
| `region-execution.kairos.catch-up.cap-ticks` | integer, 1–64 | `4` | restart | Tick bodies a late region may run back to back. `1` is the stock Folia behaviour |
| `region-execution.kairos.catch-up.budget-millis` | integer, 0–600000 | `50` | restart | Wall clock one catch-up burst may spend. `0` disables catch-up |
| `region-execution.kairos.steal.threshold-millis` | integer, 0–1000 | `3` | restart | How late a tick kept by another runner must be before this runner may take it |
| `region-execution.kairos.affinity.local-queue-size` | integer, 0–256 | `256` | restart | Ticks a runner may keep for the region it just ticked. `0` is the stock single queue |
| `region-execution.kairos.lease.timeout-seconds` | integer, 0–3600 | `0` | restart | Warn when a tick waited longer than this for its permit. `0` keeps the measurement in `/tuff scheduler` and the JFR event only |
| `region-execution.kairos.metrics.jfr` | boolean | `false` | restart | Record every executed tick and every supervisor pass as JFR events |
| `region-execution.kairos.idle-work.slice-millis` | integer, 1–100 | `1` | restart | Wall clock one slice of idle work may take |
| `region-execution.kairos.idle-work.max-added-lag-millis` | integer, ≥ 0 | `5` | restart | Lateness a tick may suffer before the whole idle path disables itself. It re-arms after five seconds without another violation; `0` disables idle work on the first late tick |
| `region-execution.kairos.idle-work.max-share-percent` | integer, 0–100 | `25` | restart | Most of a one-second window idle work may spend; `0` disables it |
| `async-compute.tick-pressure.enter-lag-fraction` | number, `(0, 1]` | `0.25` | restart | Share of regions below 18 TPS that starts pressure; `0.25` is one lagging region out of four. Ignored while the slowest region already trips `enter-min-tps` |
| `async-compute.tick-pressure.enter-min-tps` | number, `(0, 20]` | `19.0` | restart | Slowest region TPS below which one core is yielded even when the lag share is zero |
| `async-compute.tick-pressure.exit-min-tps` | number, `(0, 20]` | `19.5` | restart | Slowest region TPS at or above which a sample counts as calm. Must not be below `enter-min-tps`; the gap is the hysteresis band where nothing moves |
| `async-compute.tick-pressure.exit-windows` | integer, ≥ 1 | `3` | restart | Consecutive calm one-second samples before a core is returned. One more step follows each cooldown, so the ramp down is as gradual as the ramp up |
| `async-compute.tick-pressure.cooldown-seconds` | integer, ≥ 1 | `5` | restart | Minimum time between two reserve changes. A sawtooth signal cannot resize the pool every second |
| `async-compute.tick-pressure.max-reserve-cores` | integer, ≥ 1 | `2` | restart | Most cores the pool may give up. The effective value is lowered further so the pool budget still covers `min-threads` plus the relief reserve; a pool that cannot yield reports the ceiling as its reason |
| `async-compute.tick-pressure.step-cores` | integer, `[1, max-reserve-cores]` | `1` | restart | Cores moved per decision. One means a ramp rather than a jump |
| `metrics.per-pool` | boolean | `true` | restart | Publish per-pool entries, saturation and their JFR events |
| `metrics.per-thread` | boolean | `true` | restart | Publish the per-thread list. Disabling keeps pool totals but removes individual threads from the snapshot |

The `region-execution.kairos` block is only read while `paper-global.yml: threaded-regions.scheduler`
selects Kairos. Each default and range is also documented on
[Kairos](../scheduler/kairos.md#configuration) and [idle-safe work](idle-work.md#configuration). The
fund's floor is the count Folia starts, from `paper-global.yml: threaded-regions.threads`;
`region-execution.threads` only feeds the ledger deduction and the pool spec.

## What changing a key does not do

This list matters more than the table above, because a few fields look like levers and are not.

| You change | What actually happens |
| --- | --- |
| `region-execution.threads` | The registered pool spec and the fallback deduction change. Once the region scheduler reports its own count, the live deduction wins. Folia's tick thread count does not change: it comes from `paper-global.yml: threaded-regions.threads`, and under EDF it cannot change without a restart anyway |
| `region-execution.kairos.*` while the scheduler is EDF or work stealing | Nothing. The keys are read when the Kairos fund is constructed, and it is only constructed when `paper-global.yml` selects `kairos` |
| `async-compute.tick-pressure.*` | The thresholds of the pressure controller change. The controller itself always runs; its decisions are applied to the compute pool's budget through `applyProcessorBudget`, the same single writer the startup budget uses |
| `metrics.per-pool: false` | Pool entries disappear from the snapshot and `/tuff threads`. Degradation reasons are still collected at the top level; measurement continues |
| `metrics.per-thread: false` | Pool totals stay, individual threads leave the snapshot and the per-thread list |
| `region-execution.metrics.jfr: true` outside a measurement run | Every tick body of every region becomes an event. It is a diagnostic switch, not a permanent setting |

## Platform limits behind the keys

These are properties of the platform, not tunables of this layer. They explain why several keys are
restart-only or do less than their name suggests.

- **Region threads cannot be resized while the scheduler is EDF** (the default). The EDF scheduler
  fixes its thread arrays at construction and its `setThreads` is a silent no-op. `work-stealing`
  supports a live resize and recreates thread identities when it happens; the Kairos fund
  moves its floor live. Under EDF a tick thread count change is a restart.
- **Thread priorities are close to a no-op on Linux** unless the JVM is started with
  `-XX:ThreadPriorityPolicy=1`, and even then they are a hint to the OS scheduler. `ThreadSpec.priority`
  is recorded and printed; it is not a scheduling guarantee.
- **NUMA placement exists only for `work-stealing` region threads**, only on Linux, and only with the
  platform flag `-DPaper.NumaScheduling`. There is no NUMA knob under `thread-management`; the budget
  and the factory do not set affinity at all.
- **Virtual-thread carriers belong to the JDK.** `jdk.virtualThreadScheduler.parallelism` and
  `maxPoolSize` are shared by the server and every plugin; nothing in `thread-management` can size
  them.
- **The region pool's thread names, group and daemon flag are Folia's.** No key changes them.
- **Registration is not a merge.** Registering a pool never joins its queue or its threads to
  another pool; specialisation is preserved by construction.

## Choosing values

Two numbers cover almost every server.

**Region size in the model.** The ledger deducts the tick thread count Folia runs; it reads that from the
scheduler once the scheduler exists. `region-execution.threads` is only the fallback for the window before
that, and keeping it equal to the started count makes the first ledger honest too:

```yaml
thread-management:
  region-execution:
    threads: 4        # fallback until the scheduler reports its own count
```

The live deduction always wins. Folia still decides how many threads it creates; this key only describes
that number to the ledger before the scheduler can answer.

**Reserve.** `resources.reserve-cores` is the number of processors the managed pools never see. Keep it
at `1` unless the machine is small enough that the reserve starves the compute pool, in which case `0`
is legal but leaves GC and JIT nothing to fall back on.

The region pool itself is registered at L2 and its tick bodies are wrapped; there is nothing to enable.
The bridge is installed before Folia's region scheduler is constructed (see
[architecture](architecture.md#region-bridge-and-installation-order)). Under EDF the snapshot reports
`SCHEDULER_LIMITATION` next to the region pool: L2 is the deepest integration an unresizable scheduler
can promise.

## Tick pressure: the compute pool gives cores back

This is the one group that changes a live pool without a restart: while a region is late, the compute
pool's processor budget is lowered, and when the regions are calm it is raised again. The controller is
always active; the keys shape its response, and a calm cluster simply never moves the pool.

The signal comes from the thread layer's sampler, never from a tick report read on a region thread. Every
second the sampler publishes the region summary - the share of regions below 18 TPS, the slowest region's
TPS and the worst single tick - and the controller evaluates exactly that snapshot:

- **enter** when the lag share reaches `enter-lag-fraction`, or when the slowest region is below
  `enter-min-tps`;
- **grow** by `step-cores` on each cooldown while the regions are still behind, up to
  `max-reserve-cores` and never below the pool's floor;
- **stay** in the band between `enter-min-tps` and `exit-min-tps`;
- **release** one step per cooldown after `exit-windows` consecutive calm samples, where calm means no
  region below 18 TPS and the slowest region at or above `exit-min-tps`.

Every decision that moves the reserve is one log line with its reason and one `tuff.threads.TickPressure`
event; a pass that could not read the regions keeps the current reserve instead of guessing. The budget
is applied through the compute adapter and `applyProcessorBudget`, the same single writer the startup
budget uses, so there is no second sizing path. That number is `pool budget - reserve`, floored at the
pool's own minimum (`min-threads` plus the relief reserve); `/tuff threads` prints it as
`budget N applied of M pool core(s)` and the ledger's
`usable` next to it, because the pool may be capped by `max-threads` or by load shedding.

The policy is read once at startup and is restart-only, like the rest of this section: the thresholds
describe the monitor that was built, and silently changing them under a running controller would make
its hysteresis and cooldown impossible to reason about.

```yaml
thread-management:
  async-compute:
    tick-pressure:
      enter-min-tps: 19.0
      max-reserve-cores: 2
```

## Critical reserve and load shedding

Two mechanisms protect the pools the server cannot run without (`region-execution` and `network`), and
neither of them is a switch.

**The reserve is arithmetic.** The budget planner subtracts the critical lanes'
guaranteed minimum before the shared pools see the remainder: the network minimum, plus any region
minimum the configured tick thread deduction did not cover, plus a critical pool's own declared
reserved cores when that is larger. A compute pool whose caps add up to twenty cores therefore still
only sees what is left, and an elastic compute budget cannot resolve past it. When the reserve eats the
whole remainder the shared pools get **zero** permits and the plan says so - zero is the honest answer,
because the alternative is a permit the machine does not have. The same number is printed by
`/tuff threads` as the `reserve:` line and carried by the snapshot's `shedding.criticalReserveCores`.

The reserve is not a new sizing knob: it is derived from specs the pools already declare, so there is no
second ledger to keep in sync. The network pool is deliberately not deducted thread by thread - an event
loop parks in the selector and its default count is twice the core count - so its guarantee lives in this
reserve instead, and a managed network pool's capacity above its one-core minimum is best effort.

**Shedding is the temporary half and is always evaluated.** Its trigger is a
combination, not a single number: a critical pool has a live parked request **and** every non critical
managed pool is already at its capacity. A critical queue that waits on its own accounting, with idle
background pools, is normal back pressure and does not move anything.

A parked request is only possible for a pool at L3 or deeper. In this build `region-execution` and
`network` stop at L2 - Folia and netty own their threads and queues - so the policy reports
itself as **DORMANT** in `/tuff threads` and in `snapshot().shedding().state()`: it costs nothing and
it does not claim to protect anything. The trigger becomes reachable when a critical lane is registered
at L3; the reserve above applies either way, and `DORMANT` is a coverage statement about the platform,
not a disabled policy.

Once it fires, the policy is fixed (there are no keys for it, because a policy tuned per second is not a
policy):

| Step | Value | Why |
| --- | --- | --- |
| Withheld per decision | 1 core | A ramp, so an operator sees the reduction grow |
| Cooldown between decisions | 5 s | At most one core per five seconds, up and down |
| Calm evaluations before returning a core | 3 | Three admission decisions with no pressure, on top of the cooldown |
| Floor | the pool's declared minimum (or its reserve, if larger) | A guarantee is never shed |
| Order | lowest admission weight first: `service`, `compute-virtual`, `compute`, then `chunk-worker`/`chunk-io` | Cheap background work yields before work closer to the critical lanes |

The decision runs on the admission and release paths, so it needs no thread of its own: with no traffic
there is nothing to shed for, and the cooldown is measured on the injected monotonic clock. A shed is
never a revocation - permits already granted keep working to completion and are released normally; only
new leases are refused until the core comes back. Because an idle server may hold a shed until the next
request or release, the state is visible in the snapshot and the command instead of being a guess.

## Validation errors you can hit

| Message | Cause | Fix |
| --- | --- | --- |
| `reserveCores must not be negative` | `resources.reserve-cores` below zero | Use `0` or more; the effective reserve is floored at one anyway |
| `threads must be -1 or at least 1` | `region-execution.threads: 0` | Use `-1` for auto or a positive count |
| `enterMinTps must be in (0, 20]` | A TPS threshold outside the range | Use a value in the range, e.g. `19.0` |
| `exitMinTps must not be below enterMinTps` | Inverted hysteresis band | Keep `exit-min-tps` at or above `enter-min-tps` |
| `maxReserveCores must be at least 1` | `max-reserve-cores: 0` | Use at least `1` |
| `stepCores must be in [1, max-reserve-cores]` | A step larger than the ceiling | Lower `step-cores` or raise `max-reserve-cores` |
| `expected true or false, got '…'` | String instead of a boolean | Use literal `true` / `false` |
| `expected a whole number, got '…'` | Fractional or non-numeric count | Use an integer |
| `expected a number, got '…'` | A TPS or share written as text that is not numeric | Use a plain number |
| `unknown key, ignored` | Typo, or a key from a build that still had a switch | Remove it; the default stays in force |

A key that maps to nothing in the current schema (for example one of the removed switches) is not
reported as unknown: it is retired, silently ignored, and never appears in `/tuff reload` output.

## Related pages

- [Architecture](architecture.md) — how the values turn into pool specs and the budget ledger.
- [Coverage](coverage.md) — the level each pool reaches, and what it cannot reach.
- [Observability](observability.md) — what `/tuff threads` prints for each of these values.
- [Compute configuration](../compute/configuration.md) — the `async-compute` section, which owns the
  compute engine's own sizing.
