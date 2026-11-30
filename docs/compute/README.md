# Compute scheduler

Tuff ships one shared scheduler for CPU-bound and blocking server work: a platform worker pool plus a
virtual-thread lane. Server code and plugins submit a task, get a `CompletableFuture` back, and the
scheduler decides when it runs, on which lane and worker, and how the resources are shared between everyone
who submitted.

The workers own no region, no chunk and no entity. A task computes from a snapshot, and the result is
delivered back to the thread that owns the world state.

## Why it exists

Without a shared pool every subsystem grows its own `ExecutorService`. Each pool is sized for itself, so the
server ends up with more runnable threads than cores, and the region tick threads pay for it in context
switches. None of those pools knows about the others either, so a burst in one subsystem starves the rest,
and queues are usually unbounded.

The compute scheduler replaces that with:

- one scheduler, one queue, one backpressure story, with a platform pool and a virtual lane for blocking work;
- priorities with aging, so background work still runs under load;
- per-consumer quotas and fair-share weights, so one subsystem cannot take every worker;
- a bounded queue that refuses work instead of growing the heap;
- metrics and JFR events that describe the pool as a whole.

## Modules

| Module | Package | What lives there |
| --- | --- | --- |
| `tuff-compute` | `kz.bejiihiu.tuff.compute` | Public contracts: scheduler, tasks, priorities, consumer policies, settings, metrics |
| `tuff-compute` | `kz.bejiihiu.tuff.compute.internal` | Implementation: queue, worker pool, dispatcher, adaptive controller, metrics. No compatibility promise |
| `tuff-api` | `kz.bejiihiu.tuff.api.compute` | Plugin-facing access (`TuffCompute`), Folia handoff (`ComputeHandoff`), `Executor` adapter (`ComputeExecutor`) |
| `tuff-server` | `kz.bejiihiu.tuff.compute.config` | `config/tuff.yml` loading, validation, diffing, apply hook |

`tuff-compute` has no Minecraft, Bukkit or Paper dependency. `tuff-api` is the only module that knows about
Folia schedulers, and it is published as an API artifact for plugins.

Entry points in the repository:

- [`AsyncComputeScheduler`](../../tuff-compute/src/main/java/kz/bejiihiu/tuff/compute/AsyncComputeScheduler.java) — the scheduler contract
- [`ComputeSettings`](../../tuff-compute/src/main/java/kz/bejiihiu/tuff/compute/ComputeSettings.java) — the configuration model
- [`TuffCompute`](../../tuff-api/src/main/java/kz/bejiihiu/tuff/api/compute/TuffCompute.java) — how a plugin reaches the engine
- [`config/tuff.yml`](../../tuff-server/src/main/resources/tuff/tuff.yml) — the shipped configuration template

## Scope of this build

The engine, its public API, the configuration loader and the JFR instrumentation are in this build, and the
engine is not a switch: the server creates, starts and installs it before plugins are enabled, and plugins
only read it.

| Topic | What it means for you |
| --- | --- |
| Built-in consumers | Five, each first used when its subsystem has work. `container-sync` on the first tick of the first open menu, at most half the execution capacity with a 1024-capture queue (see [Container slot sync](container-sync.md)); `loot-unpack` on the first open of a loot container, at most half the capacity with a 512-roll queue (see [Loot unpack](loot-unpack.md)); `pathfinding` on the first path a mob asks for, at most thirty percent (see [Pathfinding](pathfinding.md)); `entity-tracking` on the first tracked entity tick, one plan per entity, four at a time, a 512-plan queue and a one-second wait (see [Entity tracking](entity-tracking.md)); `block-entities` on the first relief window that plans a hopper cluster, at most a fifth of the capacity, weight 0.5, a 64-plan queue and no expiry (see [Hoppers](block-entities.md)). All five refuse overflow, and none is a reservation. Separately, the chunk adapter uses `chunk-generation` to bound how many parallel generation stages rent a compute worker. The adapter is installed with the first world's chunk system; the consumer id is registered at start from the shipped section, or by the adapter on the first stage that actually rents a worker when the section is absent. The template sets `0.60` of the capacity, the built-in fallback is `max(1, Moonrise workers)` (see [Chunk generation rental](chunk-generation.md)). `consumers.ai-computation` stays a **reserved limit**: nothing on a stock server submits under that id |
| Automatic relief trigger | The trigger that opens a relief window for an overrunning region exists and runs. One work unit ships: the hopper cluster planner (`block-entities`) captures clusters of the overrunning region and applies their timelines back on the region. With every unit unregistered a window only moves counters, see [Region relief](region-relief.md) |

`/tuff` reports the engine state and controls its JFR recording.

Related pages: [Region relief](region-relief.md) for the offload path an overloaded region can use, and
[Plugin API](plugin-api.md) for the general submission and handoff contract.

## Getting started

1. `config/tuff.yml` is written from the bundled template the first time the configuration is loaded.
2. Adjust the sections you care about. A live reload
   applies consumer policies only; `workers.*`, `queue.capacity`, `scheduling.*`, `metrics.*`,
   `adaptive.*`, `lanes.*`, `relief.*` and `shutdown-grace-seconds` need a restart.
   `/tuff compute reload` prints which changes were applied and which were deferred.
3. From a plugin, take the scheduler in `onEnable` and submit work:

```java
final AsyncComputeScheduler compute = TuffCompute.require();
final CompletableFuture<Route> route = compute.submit(ComputePriority.NORMAL, () -> plan(snapshot));
ComputeHandoff.toEntity(this, mob, route, mob.getPathfinder()::moveTo);
```

`TuffCompute.require()` fails plugin enable when the engine is not installed or not running, which happens
during startup or shutdown. Plugins with a synchronous fallback should use `TuffCompute.scheduler()` instead.

## Command

`/tuff` is registered at startup and needs `tuff.command.compute` for its control forms, or
`tuff.command.scheduler` for the read-only `threads` and `scheduler` views. Both are granted to operators
by default. It works from the console and from players.

| Form | Shows |
| --- | --- |
| `/tuff`, `/tuff compute`, `/tuff status` | Engine summary: state, platform and virtual lane lines, queue, task counters, throughput, wait/execution averages, CPU, startup settings, recipe cache counters and redstone counters |
| `/tuff compute consumers` | Per-consumer policy, active/queued tasks, counters and latency, plus the relief, container, loot, pathfinding, tracking, hopper and trigger blocks |
| `/tuff compute tasks [n]` | Running tasks and the slowest recent completions |
| `/tuff gen` | Rented generation against the `chunk-generation` limit, queue depth, fallback and refusal counters, priority moves, and the two cancellation counters. `/tuff gen digest [radius]` hashes a square of chunks for an A/B comparison |
| `/tuff compute reload`, `/tuff reload` | Re-reads `config/tuff.yml`, applies consumer policies, lists deferred keys and validation problems |
| `/tuff compute jfr start\|stop\|dump` | Controls a JFR recording with the `tuff.compute` events |

See [Operations § Command](operations.md#command) for output details and JFR limits.

## Concepts

| Term | Meaning |
| --- | --- |
| Task | One `ComputeTask<T>`: a self-contained computation returning a non-null value |
| Consumer | A stable id that work is submitted under; carries limits, fair-share weight and a queue bound |
| Priority | `CRITICAL`, `HIGH`, `NORMAL`, `LOW`; a dispatch hint, not a reservation |
| Policy | `ConsumerPolicy`: concurrency limit, queue bound, weight, overflow policy, max queue wait |
| Lane | Platform worker pool or virtual-thread lane; the priority decides which one runs a task |
| Handoff | Delivering a finished result onto the region, entity or global context that may touch the world |

## Pages

- [Architecture](architecture.md) — components, threading model, exactly-once invariants, scheduling,
  queue behaviour, cancellation, autoscaling, JFR.
- [Plugin API](plugin-api.md) — submit, cancel, register consumers, hand results back correctly, common
  mistakes.
- [Configuration](configuration.md) — every key in `config/tuff.yml`, defaults, validation errors, presets.
- [Region relief](region-relief.md) — the offload path an overloaded region can use, its completion
  contract, the per-region overrun trigger and unit API, the `region-relief` consumer and the reserve that
  sits in the pool's worker floor.
- [Container slot sync](container-sync.md) — how the per-tick menu comparison and packet assembly move to a
  worker, when the region runs the vanilla path instead, and the counters.
- [Loot unpack](loot-unpack.md) - how the roll of a container's loot table moves to a worker, which tables
  may leave the region at all, exactly once, and the counters.
- [Pathfinding](pathfinding.md) - how a mob's path search moves to a worker: the section snapshot, the mob
  profile, which requests stay on the region, what changes for a goal, and the parity gates.
- [Hoppers](block-entities.md) - the park of a hopper whose tick is a provable no-op, what wakes it, the
  rule that keeps a hopper out of another region's containers, the cluster timeline a relief window can
  plan, and the counters.
- [Redstone at region borders](redstone.md) - the physics event that is no longer built for nobody, the reads
  a cascade remembers, the neighbour updates a region refuses, and the counters that make them visible.
- [Entity tracking](entity-tracking.md) - how the per-tick update of a tracked entity is planned on a
  worker and sent from the region: the descriptor, the pipeline slot, what stays inline, and the parity
  gates.
- [Recipe lookup cache](recipe-cache.md) - the bounded per-manager cache behind furnace, brewing and
  campfire lookups, its invalidation and its counters.
- [Map colours](map-colour.md) - how a band's dominant colour is tallied without a multiset, the
  tie-break it has to reproduce, and the allocation numbers.
- [Tuning](tuning.md) — server-type presets, lane and spill choices, symptom → knob, anti-patterns.
- [Operations](operations.md) — command, logs, metrics, JFR recordings, benchmarks, tuning, known limitations.
- [Benchmarks](benchmarks.md) — JMH numbers for the submission path, dispatch, strategies, cancellation,
  lifecycle and idle latency, with the harness caveats.
- [Chunk system](chunk-system.md) — what the chunk system's ordered streams guarantee, which stage bodies may
  rent a compute worker instead, and what would break if the whole stream moved onto this queue.
- [Chunk generation rental](chunk-generation.md) — which generation stages may run on a rented compute
  worker, the arity discriminator that keeps area-dependent stages on Moonrise, the cancellation gate,
  the queue move and the digest harness.
- [Updating from upstream](../upstream.md) — merging Folia, rebuilding the patch stack, and the build,
  test and smoke checks that gate a merge. Not specific to the compute module, but every merge has to
  keep the engine hooks alive.

## See also

The engine's threads are one of the pools the unified thread layer manages. That layer keeps a registry
and a CPU budget ledger over every pool while Folia and this engine keep their own scheduling:
[thread management](../utmi/README.md).
