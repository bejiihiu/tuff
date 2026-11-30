# Unified thread management (UTMI)

UTMI is Tuff's thread layer: one registry of every execution pool, one CPU budget ledger, one thread
factory and one metrics view for the threads the server already runs.

It is not a scheduler. Folia keeps region ticks, tick order and region ownership; the compute engine
keeps its queue, priorities and fairness. UTMI owns the accounting underneath both: which pools exist,
how many threads they have, what the CPU budget is and what happens when it runs out.

## Why it exists

A regionised server runs dozens of independent executors: region ticks, chunk workers and chunk IO,
netty event loops, the compute pool, plugin schedulers and a long tail of small service pools. Each
one is sized by a different config key, none of them knows about the others, and there is no single
place to ask "how many threads exist, who owns them and what is the machine actually doing".

Three problems follow from that:

- **No registry.** `/tps` knows regions and `/tuff compute` knows the compute engine; nothing knows
  the whole process. A new pool appears in a thread dump and nobody can say whether it is expected.
- **No shared CPU ledger.** The compute engine used to subtract region, chunk and IO threads by hand
  before sizing itself. Every new consumer would repeat that arithmetic with slightly different
  constants.
- **No per-pool accounting.** "The server has 300 threads" is not actionable; "these 12 belong to the
  chunk IO pool, 4 of them are runnable" is.

UTMI replaces that with a registry, a single budget plan, a factory that names and accounts threads,
and a snapshot that is consistent at one moment. Registration does not merge pools: a pool keeps its
owner, its queue, its ordering and its lifecycle. The layer centralises **management and visibility**,
not execution.

## What runs

- The manager is assembled from `thread-management` in `config/tuff.yml` and started at the top of the
  existing compute startup hook, before the compute engine and before Folia's region scheduler is
  constructed. It is stopped at the bottom of the compute stop hook, after the compute engine is down
  and before the world save starts. There is no switch that skips this: the layer is part of the server.
- Nine canonical pools are registered at startup: `region-execution`, `compute`, `compute-virtual`,
  `chunk-worker`, `chunk-io`, `network`, `chat`, `background`, `service`. Every registered pool has an
  entry in `/tuff threads` (unless per-pool publication is switched off), a coverage level and a budget.
- `region-execution` is registered at L2 and the `RegionThreads` bridge wraps each tick body, so Folia's
  threads are accounted while they run without changing their class, name, group, daemon flag or
  handler. The probe also reads the live thread count from Folia's region scheduler, the thread list from
  its thread group, active and idle derived from `Thread.getState()` and CPU time per thread from
  `ThreadMXBean`.
- Chunk worker, chunk IO and network are registered at L2 by their specs, but no owner hands a factory
  or a body over yet, so nothing is created or wrapped: the printed level is the intent, not proof of
  accounting. Chat, the generic background executor and short lived services stay at L1 because Paper
  owns them and exposes no hook to take them over.
- The compute engine registers `compute` and `compute-virtual` at L1 first; the compute adapter
  re-registers them at L4 and L2 once the engine hands its threads and budget over. That ordering is
  visible in `/tuff threads` for the moment between the two, and it is the honest state, not a mode.
- The CPU ledger is computed from the processor topology, the configured reserve and the live
  deductions, and re-derived when the registered pool set changes or when the pool sizes settle after
  startup. It reports itself degraded when
  the arithmetic cannot cover what the pools declared.
- A thread factory, a lease controller and the registry are implemented and covered by tests: naming,
  daemon flag, group, handler, per-pool accounting, permits, idempotent release, waking waiters on
  shutdown.
- Metrics are always collected: per-pool counters, saturation, CPU and the per-thread list when
  `metrics.per-thread` is on. Nothing has a "collect metrics" switch.
- `/tuff threads` prints the state, the pools, their coverage and degraded reasons, the unknown-thread
  count and the settings that need a restart.
- Eight `tuff.threads.*` JFR events describe pool state, thread creation and termination, saturation,
  budget changes, lease timeouts, unaccounted threads and the compute pool's tick pressure decisions.
- `/tuff scheduler` reports the region scheduler. Under the Kairos fund it prints the fund, the tick
  queues, the supervisor, the permit waits, the tick policies and the idle path; under EDF or work
  stealing it names the configured thread count and says that there is no fund telemetry.

## Load shedding

The shedding policy is always evaluated. It exists so that under sustained pressure the layer can ask a
critical lane to give a core back, and it reports itself honestly:

| State | Meaning |
| --- | --- |
| `DORMANT` | The policy is armed but no critical pool can actually lease a core back, so nothing is shed |
| `ARMED` | Pressure is present and the policy is ready to act |
| `SHEDDING` | A core is being withheld from a pool |

`DORMANT` is the state a stock server sits in, because the pools that could lease are not managed at
L3/L4 yet. That is a coverage statement, not a switch: the arithmetic runs on every sample and the
report shows the reserve it holds.

## Coverage, not switches

Coverage levels L0–L4 are the vocabulary of this layer and they describe how deep the layer reaches into
a pool, not what an operator turned on:

| Level | What it means |
| --- | --- |
| L0 | Not registered; the layer knows nothing about the pool |
| L1 | Registered and observed: counters and state, no control |
| L2 | Threads are created or wrapped by the layer and accounted while they run |
| L3 | The pool takes leases or admission from the layer |
| L4 | The pool takes its threads and its processor budget from the layer |

A pool's level is a property of the pool, fixed by how much of it the server lets the layer reach. See
[coverage](coverage.md) for the per-pool matrix and the reason each pool stops where it does.

## Kairos and the tick policies

The live region scheduler is chosen in exactly one place: `paper-global.yml`,
`threaded-regions.scheduler`. Selecting `kairos` there is the only thing that activates the tick fund;
nothing in `config/tuff.yml` chooses or enables a scheduler. The fund itself is elastic, grows from a
floor and retires idle threads, and its limits are the `region-execution.kairos.*` keys.

The tick policies around the region pool — soft affinity with stealing, bounded catch-up, permit-wait
reporting, per-tick and per-pass JFR recording, and idle-safe work — are always active with their
configured numbers. Records are written only when the relevant `metrics.jfr` key is on.

None of them raises the region pool's coverage. The threads are still created by Folia's factory and
only their bodies are wrapped, so `region-execution` stays at L2 whatever the scheduler does with a tick.
The fund, its ceiling, the policies, the log lines and the rollback are on
[the Kairos page](../scheduler/kairos.md); the contract for work a parked tick thread may run is on
[idle-safe work](idle-work.md).

## Relation to the compute scheduler

The compute engine is one of the pools, not a second centre:

- `compute` (platform workers) and `compute-virtual` (virtual lane) are registered as pools with
  `PoolKind.COMPUTE` and `PoolKind.VIRTUAL`. UTMI never owns their queue, their priorities or their
  worker loop.
- The adapter registers `compute` at L4 and `compute-virtual` at L2, and the engine takes its platform
  workers from the provider and its processor budget from the resource controller. The engine's own
  `SchedulerMetrics` remains the source of truth for task counters, queue depth and throughput.
- Sizing has one source: a managed compute pool reads `ThreadResourceController`; there is no second
  arithmetic path for it. UTMI computes its own ledger from live pool sizes, and `StandaloneThreadBudget`
  evaluates the same planner when the layer did not start.
- Region relief is a compute consumer, not a tenth pool. The relief reserve is part of the compute
  pool's worker floor (`min-threads + reserved-cores`), so an adaptive shrink or keep-alive retirement
  cannot take it away, and the engine refuses to run fewer workers than its floor under tick pressure.
  See [region relief](../compute/region-relief.md).
- The rule for the integration is one source per number: UTMI owns capacity, compute owns domain
  metrics, and no value is summed across the two layers.

Start with [`docs/compute/`](../compute/README.md) for what the compute engine does with the CPU it is
given.

## Limits in this build

Saying "observe only" is not enough; this is the exact list of limits in this build, and why each one
exists.

| Limit | Effect today | Why |
| --- | --- | --- |
| Region threads created or owned by UTMI | The pool is registered at L2 and each tick body goes through `ThreadFactoryProvider.wrap`, so region threads are accounted while they run. Folia still creates its own `TickThreadRunner` objects: the class, name, group, daemon flag and uncaught handler stay Folia's | L2 is the deepest honest level here. Creating the threads elsewhere needs a replacement scheduler, not a wrapper: ownership checks, `AsyncCatcher` and the shutdown contract all key off the concrete tick thread class |
| Queue depth for the chunk, netty, chat and background pools | Chunk worker, chunk IO and netty report `queued = -1`; the chat executor reports its own queue size (always zero for its cached handoff queue) and the background pool reports the `ForkJoinPool` queued task count. `active` can be a state approximation | Moonrise has no queue-depth getter and netty keeps its internal queues private; the chat and background executors do expose counters, and they are reported as they are |
| Region queue depth and tick-start latency | Snapshots report `queued = -1` for the region pool | `RegionTaskQueueData.hasTasks()` is a boolean and the prioritised queues have no public size; `startOvershoot` is not exposed by the tick report |
| Per-region tick breakdown | The region lines are one aggregate over all regions; there is no per-region row, and only the 5 s and 15 s windows are read | Per-region windows belong to the region handle and are updated per tick; `/tps` remains the region view, see [observability](observability.md) |
| Live reload of `thread-management` | Every key is restart-only and `/tuff reload` says so | The runtime bakes its pool set and sampling policy in at start; a live change would be a promise the manager cannot keep |
| Service pools beyond L1 | `chat`, `background` and `service` are observed and always will be until Paper exposes a hook | Paper owns those executors; the layer reports `OBSERVE_ONLY` rather than pretending to manage them |

## Pages

- [Architecture](architecture.md) — components, coverage levels L0–L4, the current pool matrix, the
  region bridge, the budget model, thread safety, lifecycle and the invariants that must not be broken.
- [Configuration](configuration.md) — every key under `thread-management:`, its default, whether it is
  restart-only, and the platform limits that make some keys do less than they look.
- [Coverage](coverage.md) — the L0–L4 matrix per pool: what each level buys, where each pool stops and
  what stays outside UTMI by design.
- [Observability](observability.md) — `/tuff threads`, what a snapshot contains, `tuff.threads.*` JFR
  events, unknown threads and why server-wide tick metrics do not exist on Folia.
- [Tuning](tuning.md) — presets for real server types, the arithmetic behind thread counts and
  budgets, what is restart-only, how to verify a change, and
  [running the server behind a proxy](tuning.md#running-behind-a-proxy).
- [Idle-safe work](idle-work.md) — the only contract for work a tick thread may run while it has
  nothing to tick: what qualifies, the guards, the one producer shipped in this build and the counters.

## Quick start

The layer runs with the server and needs no keys to work. The shipped limits are:

```yaml
thread-management:
  resources:
    reserve-cores: 1
  region-execution:
    threads: -1
```

Then check what it sees:

```
/tuff threads
```

The command needs `tuff.command.compute` for its control forms, or `tuff.command.scheduler` for the
read-only thread and scheduler views; both are granted to operators. It works from the console. There is
no separate thread-management command; `/tuff` is the single entry point.
