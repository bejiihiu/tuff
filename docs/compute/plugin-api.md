# Plugin API

Everything here lives in `tuff-api` under `kz.bejiihiu.tuff.api.compute`, except the task model, which is in
`tuff-compute` under `kz.bejiihiu.tuff.compute`. Add the API artifact to the plugin build:

```kotlin
dependencies {
    compileOnly("kz.bejiihiu.tuff:tuff-api:26.3.build.<N>-stable")
}
```

That coordinate is on GitHub Packages and only exists for a release build: `<N>` is the release tag
`v26.3.build.<N>`. A `./gradlew publishToMavenLocal` build is `26.3.local-SNAPSHOT` and only exists in
your `~/.m2`; the repository block for Packages is in the [README](../../README.md#using-the-api).

Tuff is the server, not a plugin, so there is no `depend:` entry to add. The classes are on the server
classpath at runtime.

## Reaching the engine

```java
import kz.bejiihiu.tuff.api.compute.TuffCompute;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;

final AsyncComputeScheduler compute = TuffCompute.scheduler().orElse(null);
if (compute == null) {
    getLogger().warning("Tuff compute is unavailable; falling back to synchronous work");
}
```

| Method | Behaviour |
| --- | --- |
| `TuffCompute.scheduler()` | `Optional<AsyncComputeScheduler>`; never throws, empty when the engine is unavailable |
| `TuffCompute.require()` | The scheduler, or `IllegalStateException` with a diagnostic message |
| `TuffCompute.isAvailable()` | Cheap null check; says nothing about the scheduler accepting work |
| `TuffCompute.executor(consumerId)` | `ComputeExecutor` shortcut for `new ComputeExecutor(require(), id)` |
| `TuffCompute.relief()` | `Optional<ReliefApi>`; the region relief path, empty when it is unavailable |

`isAvailable()` and a non-empty `scheduler()` do not prove that submissions will be accepted: a scheduler
can be shutting down. Always handle `ComputeRejectedException` and `ComputeShutdownException`.

The scheduler is process-wide and owned by the server. The server bootstrap creates it, starts it and
installs it before plugins enable; plugins never call `start()`, `shutdown()` or `TuffCompute.install()`.
If the configuration disables the engine, the bootstrap installs nothing and `scheduler()` is empty. The
`/tuff` command reports the engine state and reloads the configuration.

## Submitting work

```java
final CompletableFuture<Route> future = compute.submit(() -> plan(snapshot));          // default consumer, GENERAL, NORMAL
final CompletableFuture<Route> urgent = compute.submit(ComputePriority.HIGH, () -> plan(snapshot));
final CompletableFuture<Route> typed = compute.submit(
    "pathfinding",
    ComputeTaskType.PATHFINDING,
    ComputePriority.NORMAL,
    () -> plan(snapshot)
);
```

All three return a `CompletableFuture` and throw on refusal. When the task id, state and cancellation flag
matter, use `enqueue`:

```java
final ComputeTaskHandle<Route> handle = compute.enqueue(
    new ComputeRequest<>("pathfinding", ComputeTaskType.PATHFINDING, ComputePriority.NORMAL, () -> plan(snapshot))
);
ComputeHandoff.toEntity(this, mob, handle, mob.getPathfinder()::moveTo);

// superseding request, mob removal, plugin disable:
// handle.cancel();
```

`ComputeRequest.of(task)` and `ComputeRequest.of(priority, task)` build requests for the default consumer
with `GENERAL`. A request can also carry an optional diagnostic `label` (the five-argument constructor, or
`ComputeRequest.of(label, task)`): it is trimmed to 64 characters, appears in JFR task events and in handle
diagnostics, and never affects scheduling, ordering or quotas. `handle.label()` returns it when present.

### What a task may do

A task body runs on a scheduler worker. It may:

- read immutable snapshots, arrays and values captured before submission;
- allocate, compute, parse, hash, sort, search;
- call thread-safe library code that does not touch the world;
- throw, including checked exceptions.

It may not read or write blocks, entities, inventories, scoreboards, chunk state or any object whose
ownership belongs to a region. It also may not block waiting for a region thread. See
[Common mistakes](#common-mistakes).

A task must return a non-null value. Returning `null` is treated as a task bug and fails the future with a
`NullPointerException`; use `Optional` when absence is meaningful.

### Priorities

| Priority | Use it for | Cost of getting it wrong |
| --- | --- | --- |
| `LOW` | Blocking or IO-bound work that may wait, speculative prefetch, cache warm-up | Routed to the virtual lane; never use `LOW` for CPU-bound work. Too much `LOW` also wastes the lane |
| `HIGH` | Work that gates region progress: a block decision, a spawn decision | Too much `HIGH` makes `NORMAL` behave like `LOW` |
| `NORMAL` | Ordinary compute work; the default | — |
| `CRITICAL` | Work a player is actively waiting for right now | A flood of `CRITICAL` degrades scheduling into FIFO and defeats aging |

Priority orders *dispatch within a lane*. It does not preempt a running task, does not reserve a worker, and
does not override consumer quotas or fair-share weights. `LOW` always runs on the virtual lane; aging changes
the order of work inside a lane, it never moves a `LOW` task onto the platform lane. `HIGH` and `CRITICAL`
never spill. `NORMAL` may spill only while the platform lane is saturated and a spill threshold is met.

## Consumers

A consumer is a stable id with limits attached. Two ways to get one:

```java
// 1. Declare it with an explicit policy. Idempotent by id, safe across plugin reloads.
compute.registerConsumer(ComputeConsumer.of(
    "map-colour-cache",
    ConsumerPolicy.relative(0.25)          // at most a quarter of the execution capacity, capped, not reserved
));

// 2. Just submit under the id. With allow-dynamic-registration it is registered from config/default.
compute.submit("map-colour-cache", ComputeTaskType.CUSTOM, ComputePriority.NORMAL, () -> rebuild(snapshot));
```

`ComputeConsumer.of(id, policy)` allows every task type up to `CRITICAL`. The four-argument `of` restricts
types and priority:

```java
compute.registerConsumer(ComputeConsumer.of(
    "map-colour-cache",
    Set.of(ComputeTaskType.CUSTOM),
    ComputePriority.NORMAL,
    ConsumerPolicy.relative(0.25)
));
```

`allowedTaskTypes` must contain at least one type: it is the complete set the consumer may submit.
`maxPriority` is the highest level it may submit. A submission is refused with `TASK_TYPE_NOT_ALLOWED` when
the type is not in the set and with `PRIORITY_NOT_ALLOWED` when the priority outranks `maxPriority`;
`ComputeConsumer.allows(taskType, priority)` evaluates the same rule.

Policy helpers:

| Call | Meaning |
| --- | --- |
| `ConsumerPolicy.defaults()` | Whole execution capacity, weight 1.0, no queue bound, `REJECT`, no expiry |
| `ConsumerPolicy.relative(0.25)` | At most 25% of the current execution capacity (platform workers plus virtual-lane permits), minimum 1 |
| `ConsumerPolicy.absolute(3)` | Exactly 3 concurrent tasks; not capped by the capacity, and the lanes may be unable to fill all 3 slots |

Relative limits are a share of the *current* capacity, so they follow adaptive resizing and the lane
permits. They are a cap, never a reservation: a consumer with `0.5` is not guaranteed half the workers. An
absolute limit is a fixed count across both lanes; if the capacity is smaller, the extra slots stay empty,
and a bigger capacity does not widen it.

`registerConsumer` replaces an existing policy with the same id, which makes plugin enable/disable cycles
safe. `unregisterConsumer(id)` cancels queued work of that consumer with `CONSUMER_UNREGISTERED`; tasks that
already started are not cancelled — they run to completion and their future completes with the produced
value, because workers are never interrupted. `updateConsumerPolicy(id, policy)` requires the consumer to be
registered and applies the new limits from the moment it returns.

## Results, failures and refusals

| Outcome | Future completes with | Handle state |
| --- | --- | --- |
| Body returns a value | The value | `COMPLETED` |
| Body throws | The original throwable | `FAILED` |
| Cancelled before start | `ComputeCancelledException` with a reason | `CANCELLED` |
| Cancelled while running | `ComputeCancelledException` after the body returns | `CANCELLED` |
| Queue wait expired | `ComputeCancelledException` `QUEUE_EXPIRED` | `CANCELLED` |
| Evicted by `DROP_OLDEST` | `ComputeCancelledException` `EVICTED` | `CANCELLED` |

On the future object itself, cancellation is a normal `CompletableFuture` cancellation: `future().isCancelled()`
returns `true`, and `get()` / `join()` throw the `ComputeCancelledException` directly rather than wrapping it
in `ExecutionException` (it extends `CancellationException`). Dependent stages such as `thenAccept` and
`whenComplete` see the same exception as the completion error.

Refusals throw from the submission call, not from the future:

| Exception | Reason | What to do |
| --- | --- | --- |
| `ComputeRejectedException` | `QUEUE_FULL` | Shed, retry later, or lower the submission rate |
| | `CONSUMER_QUEUE_FULL` | The consumer's own bound; back off for that consumer |
| | `CONSUMER_UNKNOWN` | Dynamic registration is off and the id is not configured |
| | `TASK_TYPE_NOT_ALLOWED` | The consumer's allowed types do not include this one |
| | `PRIORITY_NOT_ALLOWED` | Priority outranks the consumer's maximum |
| `ComputeShutdownException` | - | The scheduler is not running or is shutting down; do not retry |

A rejection is a normal, recoverable outcome and the caller keeps ownership of the task: nothing was
queued, no slot was consumed, and the task will never run.

## Cancellation

```java
final ComputeTaskHandle<Route> handle = compute.enqueue(
    new ComputeRequest<>("pathfinding", ComputeTaskType.PATHFINDING, ComputePriority.NORMAL, () -> plan(snapshot))
);

// later, e.g. the mob died or the request was superseded
handle.cancel();
```

A body that runs in slices and wants to stop early has to see the flag. The handle does not exist until
`enqueue` returns, so publish it through a holder and treat "not published yet" as "keep working":

```java
final AtomicReference<ComputeTaskHandle<Route>> self = new AtomicReference<>();
final ComputeTaskHandle<Route> handle = compute.enqueue(new ComputeRequest<>(
    "pathfinding", ComputeTaskType.PATHFINDING, ComputePriority.NORMAL,
    () -> {
        for (int step = 0; step < steps; step++) {
            final ComputeTaskHandle<Route> mine = self.get();
            if (mine != null && mine.isCancellationRequested()) {
                return fallbackRoute;    // any non-null value of your own
            }
            // ... one slice of the search ...
        }
        return route;
    }
));
self.set(handle);
```

Workers are never interrupted, so `Thread.currentThread().isInterrupted()` is not a cancellation signal here;
the handle flag is the only one. Consumer removal is narrower than a task cancel: only work that has not
started is cancelled with `CONSUMER_UNREGISTERED`, while running work finishes and delivers its result.

Cancelling the future is equivalent: `future.cancel(true)` routes to `handle.cancel()` and never interrupts
the worker. After cancellation `future.isCancelled()` is `true`, and `get()`/`join()` throw the
`ComputeCancelledException` directly. `cancel()` returns `false` if the task already ended; it is idempotent.

`queueWaitNanos()` and `executionNanos()` return `-1` until the corresponding phase has happened.

## Delivering results back to the server

A worker may not touch the world. `ComputeHandoff` attaches a completion callback and schedules it on the
thread that owns the target.

### Region

```java
ComputeHandoff.toRegion(this, location, future, result -> {
    block.setType(result.material(), false);      // runs on the region that owns location
});
```

`toRegion` with a `Location` captures world and chunk coordinates immediately, before the future completes,
so the callback never dereferences a mutable `Location` from a worker. There is also a `(world, chunkX,
chunkZ)` overload when you have coordinates instead of a location.

### Entity

```java
ComputeHandoff.toEntity(this, mob, future, route -> mob.getPathfinder().moveTo(route));
```

Use the entity variant for anything that acts on one entity. The entity scheduler follows it across
regions and worlds, and reports retirement when it was removed first.

### Global region

```java
ComputeHandoff.toGlobal(this, future, weather -> world.setStorm(weather.storm()));
```

Use it for work that belongs to no specific region: time, weather, global counters that must be touched on
the global thread.

### Delivery rules

- A cancelled task delivers nothing. Cancellation is a normal outcome, not an error, and is never passed to
  the failure handler.
- A failed task passes the original throwable to `onFailure`, on the target context when possible.
- A removed entity produces `HandoffException(ENTITY_RETIRED)`. That callback runs inside the entity
  scheduler's retired path, which is critical region code: it must not load chunks, remove entities or
  mutate world state, only log or release plugin-owned resources.
- A plugin disabled before delivery produces `HandoffException(PLUGIN_DISABLED)`. A task already scheduled
  and then cancelled by Bukkit because the plugin got disabled is dropped silently; the server invokes no
  callback for that case.
- A target region or world that no longer exists means the scheduled task is discarded. That is a silent
  skip by design.
- Every call delivers at most once and never joins the future. Do not hand the same future to two handoff
  calls unless applying the result twice is intended.

The overload without `onFailure` logs delivery and computation failures through the plugin logger at
`SEVERE`.

## Region relief

`ComputeHandoff` is the general path: submit anything, deliver the result wherever it belongs. Region
relief is the narrower one for a region thread that is behind. The caller captures a snapshot on its
own thread, a pool worker computes a value from it, and the value comes back on the same thread,
together with an explicit statement of what happened to it.

Relief is always on and always optional. It has its own consumer (`region-relief`), its own queue
bound, an in-flight cap per region and a core reserved for it under tick pressure, so relief work
cannot starve ordinary submissions and ordinary submissions cannot starve relief. There is no flag to
turn it on and no flag to turn it off: when the pool cannot take the request, the same work runs
inline.

### A request

```java
import java.time.Duration;
import java.util.List;
import java.util.logging.Level;
import kz.bejiihiu.tuff.api.compute.ReliefExecution;
import kz.bejiihiu.tuff.api.compute.ReliefHandle;
import kz.bejiihiu.tuff.api.compute.ReliefOutcome;
import kz.bejiihiu.tuff.api.compute.ReliefRequest;
import kz.bejiihiu.tuff.api.compute.TuffCompute;

/** Runs inside a block place handler, so the caller owns the region of {@code block}. */
void resendMapColour(final Block block) {
    final ReliefApi relief = TuffCompute.relief().orElse(null);
    if (relief == null) {
        this.rebuildNow(block);                       // no relief path on this server
        return;
    }
    final ReliefHandle handle = relief.submit(
        ReliefRequest.<List<Cell>, byte[]>builder(this.plugin, block.getLocation())
            .label("map-colour")
            .waitBudget(Duration.ofMillis(50))
            .snapshot(() -> captureCells(block))       // here, on the region thread
            .compute(cells -> ColourMap.render(cells)) // on a pool worker
            .complete(outcome -> {                     // back on the region thread
                switch (outcome) {
                    case ReliefOutcome.Applied<byte[]> applied -> this.map.set(applied.value());
                    case ReliefOutcome.Rejected<byte[]> rejected -> this.markDirty(rejected.reason());
                    case ReliefOutcome.Failed<byte[]> failed -> this.plugin.getLogger()
                        .log(Level.WARNING, "map colour failed", failed.failure());
                }
            })
            .build()
    );
    if (handle.execution() == ReliefExecution.REFUSED) {
        this.rebuildNow(block);                        // nothing ran, and nothing will
    }
}
```

### What runs where

| Piece | Thread | May touch the world |
| --- | --- | --- |
| `snapshot()` | the region thread that submits, exactly once | yes: this is where you copy what you need |
| `compute(snapshot)` | a compute worker, or the region thread when the result runs inline | no |
| `complete(outcome)` | the region thread that owns the location | yes, for `Applied` only |

The snapshot is part of the request: a fallback to inline execution reuses it and does not call the
supplier again. Everything it hands over is treated as immutable, so copy anything that lives.

### The submission verdict

`submit` returns a handle whose `execution()` answers one question: did the body run off the region.

| Verdict | Meaning | What the caller does |
| --- | --- | --- |
| `ASYNC` | accepted; the body is queued for a worker | return, the callback follows |
| `INLINE` | the body already ran on the calling thread, and the callback already ran too | nothing; it is done |
| `REFUSED` | nothing was queued and nothing ran; no callback follows | the caller still owns the work |

A refusal is a normal outcome, not an error: it happens when the wait budget is zero, or when the
region stopped before the body started. Any `submit` that throws means the call itself was wrong - the
plugin is not enabled, the API is shut down, or the caller is not the ticking thread of the region
that owns the location - and nothing was queued.

### The outcome

Exactly one `ReliefOutcome` is delivered per request that ran, on the region thread:

| Outcome | Meaning |
| --- | --- |
| `Applied(execution, value)` | the value was computed and is yours to apply; `execution()` is where the body really ran, which is `INLINE` when a queued request expired and reran on the region thread |
| `Rejected(execution, reason)` | nothing is applied: `STALE` (the snapshot version moved on), `EXPIRED` (the value arrived after the wait budget), `CANCELLED` (you cancelled it), `DROPPED` (the region or the world went away) |
| `Failed(execution, failure)` | the body threw, or it returned `null`; the original throwable is delivered as it was thrown |

A failing body is never retried: it would fail again and only cost the region time.

### Wait budget

`waitBudget` bounds how long the caller is willing to wait for a pool result. A value that arrives
after it is discarded as `EXPIRED` instead of applied. Two rules keep it honest:

- work that ran inline is never expired: the region already paid for it, so dropping the value would
  throw away time that was already spent;
- `Duration.ZERO` means "do not hand this to anyone": the request is refused before it reaches the
  queue, and no snapshot is taken.

Without a budget the caller waits as long as the relief path needs. The engine still bounds that: a
queued relief request that waits longer than the consumer's queue wait (two seconds by default) runs
inline instead of arriving late.

### Cancellation

```java
// the mob died, the request was superseded, the plugin is disabling
handle.cancel();
```

Cancellation is cooperative and never interrupts anything. A queued request still runs and its value
is discarded; what `cancel()` guarantees is that the value is not applied and that the outcome is
`Rejected(CANCELLED)`. Called on the region thread, it reports the cancellation before it returns;
called from anywhere else, it reports it later on the region thread, and never on the calling thread.
After the request reached its terminal state `cancel()` returns `false` and changes nothing.

### Staleness

A result computed from a snapshot that the world has moved past should not be applied. Say which
version the snapshot belongs to and the API decides:

```java
.snapshotVersion(() -> this.mapVersion.get())
```

The version is read on the region thread when the request is submitted and again right before the
result would be applied; a version that moved in between discards the result as `STALE`. A request
without a version is never stale, which is right for a snapshot that carries everything the apply
needs - a colour array, a list of blocks, a `BlockData` copy.

### Threading and lifetime

- The callback runs on the region thread, at most once. It is the only place a result may be applied.
- Two cases drop the callback instead of running it: the plugin was disabled while the request was in
  flight, and the region could not accept the delivery at all (it stopped, or the server is shutting
  down). Plugin code never runs off-region, and never after `onDisable` returned.
- `TuffCompute.relief()` is empty while the server has no relief path, and after it shut the API down.
  A `submit` on an API instance that was shut down throws `IllegalStateException`; do not retry it.
  Requests that were already in flight are not cancelled by the shutdown: they finish, or fail as
  `DROPPED` when the engine stops under them.
- `isDone()` reports whether the request reached its terminal state, so a plugin can tell "still
  running" from "finished, callback already went out".

### When relief is worth it

Relief buys the region thread time, and it costs a handoff. The handoff itself is small - an enqueue, a
wake-up, and a task back on the region queue - but it is not free, and neither is the snapshot.

**A win:**

- the body is expensive relative to the handoff: tens of microseconds to milliseconds, not a handful
  of arithmetic operations. Polygon fills, flood fills, path searches, sorting large lists, rendering
  map pixels, parsing a structure;
- the snapshot is cheap: an immutable copy of the few numbers and arrays the computation needs;
- the caller does not need the value right now. It can render the old value for a tick, mark itself
  dirty, and let the callback publish the new one;
- the result can be stale or lost without breaking correctness - because it has a version, is derived
  data, or is recomputed on the next change.

**Not a win:**

- a body that costs less than the handoff. Inline execution is strictly cheaper; relief would only add
  a queue entry and a task;
- a snapshot that copies the world. Copying blocks, entities or a chunk section costs the region
  exactly what the computation would have, and then the result arrives later as well. Offload only
  what you can copy cheaply; anything else belongs on the region thread or behind a cache;
- anything the caller then waits for. `join()`, `get()` or a spin on the handle turns a relief request
  into a synchronous call with extra steps, and a region thread that waits stops its whole region;
- per-tick ordering. Relief gives no ordering relative to other ticks or other requests: two requests
  may be applied in any order, and one may be applied a tick later or inline. Ordered work belongs on
  the region thread;
- work that must be applied this tick. The relief path may deliver on the next tick, after the queue
  wait, or inline; a feature that breaks if the value is one tick late should not use it.

The relief counters live under `region-relief` in `/tuff compute consumers`: `requests`, `accepted`,
`inlineFallbacks`, `completed`, `stale`, `failed`, `dropped` and the estimated region time saved. They
count what the engine did with the request, not what your callback decided afterwards: a value you
discard because it was cancelled or late still counts as delivered. The label of a request is yours -
it names the request in your logs and in the exceptions this API throws - and does not split those
counters.

## Executor adapter

Some APIs only accept an `Executor`. `ComputeExecutor` is the bridge:

```java
final Executor executor = new ComputeExecutor(
    compute, "map-colour-cache", ComputePriority.NORMAL, ComputeExecutor.RejectionPolicy.CALLER_RUNS);
cache.rebuildAsync(executor);
```

| Constructor | Defaults |
| --- | --- |
| `(scheduler, consumerId)` | `NORMAL`, `GENERAL`, `CALLER_RUNS`, failures logged to the system logger |
| `(scheduler, consumerId, priority, rejectionPolicy)` | `GENERAL` |
| `(scheduler, consumerId, priority, taskType, rejectionPolicy, failureHandler)` | Everything explicit |

`execute(Runnable)` semantics:

- a normal submission runs on a worker;
- `ComputeRejectedException` is handled by the rejection policy: `CALLER_RUNS` runs the command on the
  calling thread (exceptions propagate to the caller, like `CallerRunsPolicy`), `DROP` discards it;
- `ComputeShutdownException` drops the command, because there is no safe context left to run it in;
- a task body that throws is reported to the failure handler, never to the engine;
- after `shutdown()`, `execute` throws `RejectedExecutionException`. `shutdown()` only detaches the adapter
  and never stops the shared engine.

Choose `DROP` when running on the calling thread would violate the caller's threading assumptions, for
example when the caller is a region thread and the work is only an optimisation.

## Common mistakes

### Touching the world from a task body

```java
// wrong: a worker owns no region
compute.submit(() -> {
    block.setType(Material.STONE);        // IllegalStateException, data race, or both
    return true;
});
```

Folia guards region ownership, so this usually throws — but "usually" is not a guarantee, and reading a
live object is just as wrong as writing it. Capture a snapshot on the owning thread first:

```java
final BlockData snapshot = block.getBlockData().clone();
final CompletableFuture<Boolean> changed = compute.submit(() -> analyse(snapshot));
ComputeHandoff.toRegion(this, location, changed, result -> {
    if (result) {
        block.setBlockData(snapshot, false);
    }
});
```

### `join()` or `get()` on a region thread

```java
// wrong: this region stops ticking until the task finishes
final Route route = compute.submit(() -> plan(snapshot)).join();
```

A region thread that blocks stops its region's tick loop. If the task needs that region to make progress —
directly or through another handoff — the server deadlocks. Submit, return, and use `ComputeHandoff`. If the
result is genuinely needed synchronously, run the computation on the calling thread instead of submitting
it.

### Ignoring rejection

`submit` throws when the queue is full. Dropping that exception silently loses work. Either catch
`ComputeRejectedException` and decide, or use `ComputeExecutor` with `CALLER_RUNS` so nothing is lost.

### Assuming priority preempts

Submitting `CRITICAL` does not pause a running `LOW` task, does not bypass a consumer quota and does not
reserve a worker. Keep task bodies small; a single long task occupies a slot for its whole duration.

### A consumer id per request

`"pathfinding-" + uuid` creates an unbounded number of consumer streams, each with its own queue, quota
and metrics entry. Use a stable id per subsystem and put the identity in the task payload.

### Forgetting to cancel on disable

Queued tasks and futures survive a plugin disable. Cancel handles in `onDisable`, or rely on
`ComputeHandoff` reporting `PLUGIN_DISABLED`, and never keep a callback that touches unloaded plugin state.

## When the engine is unavailable

On a server the engine is either installed and running or absent. `TuffCompute.scheduler()` is empty when
startup failed, when the engine has not started yet, or during shutdown. Decide at `onEnable` whether the
plugin can work without it. `/tuff` reports which of those states the server is in.

There is no configuration that creates a server without the engine: `config/tuff.yml` carries limits only.

Fallback pattern:

```java
private AsyncComputeScheduler compute;

@Override
public void onEnable() {
    this.compute = TuffCompute.scheduler().orElse(null);
    if (this.compute == null) {
        getLogger().warning("Tuff compute is unavailable; pathfinding runs on the region thread");
    }
}

private CompletableFuture<Route> planAsync(BlockPos from, BlockPos to) {
    if (this.compute == null) {
        return CompletableFuture.completedFuture(planSync(from, to));   // caller is on the region thread
    }
    return this.compute.submit("pathfinding", ComputeTaskType.PATHFINDING, ComputePriority.NORMAL,
        () -> planSnapshot(from, to));
}

private void submitOrRun(Runnable work) {
    if (this.compute == null) {
        work.run();                    // correct only if the caller owns the state work touches
        return;
    }
    try {
        this.compute.submit("my-plugin", ComputeTaskType.CUSTOM, ComputePriority.NORMAL, () -> {
            work.run();
            return Boolean.TRUE;
        });
    } catch (ComputeRejectedException | ComputeShutdownException refused) {
        work.run();
    }
}
```

Do not retry a `ComputeShutdownException`. Do not busy-retry a `QUEUE_FULL`; back off, shed, or run the work
on the caller if that is safe.

## API reference

`AsyncComputeScheduler`:

| Method | Notes |
| --- | --- |
| `submit(ComputeTask<T>)` | Default consumer, `GENERAL`, `NORMAL` |
| `submit(ComputePriority, ComputeTask<T>)` | Default consumer, `GENERAL` |
| `submit(String, ComputeTaskType, ComputePriority, ComputeTask<T>)` | Fully specified, returns the future |
| `enqueue(ComputeRequest<T>)` | Fully specified, returns the handle |
| `registerConsumer(ComputeConsumer)` | Idempotent by id |
| `unregisterConsumer(String)` | Cancels queued work of that consumer; running work finishes and delivers its result |
| `updateConsumerPolicy(String, ConsumerPolicy)` | Consumer must exist |
| `consumer(String)` / `consumerIds()` | Introspection |
| `metrics()` | Snapshot of counters and gauges |
| `settings()` | The settings this scheduler was created with |
| `state()` / `isRunning()` | Lifecycle |

`ComputeTaskHandle<T>`: `taskId()`, `consumerId()`, `taskType()`, `priority()`, `submittedAt()`, `future()`,
`state()`, `cancel()`, `isCancellationRequested()`, `isCancelled()`, `isDone()`, `queueWaitNanos()`,
`executionNanos()`, `failure()`.

`ReliefApi`:

| Method | Notes |
| --- | --- |
| `submit(ReliefRequest<S, R>)` | Region thread only; returns a `ReliefHandle`; throws when the API is shut down, the plugin is disabled, or the caller does not own the region |
| `isShutdown()` | `true` once the server stopped accepting relief work |

`ReliefRequest.Builder<S, R>`: `label(String)`, `waitBudget(Duration)`, `snapshotVersion(LongSupplier)`,
`snapshot(Supplier)`, `compute(Computation)`, `complete(Consumer)`, `build()`. The last three are
required.

`ReliefHandle`: `execution()`, `label()`, `cancel()`, `isCancelled()`, `isDone()`.

`ReliefOutcome<R>`: `Applied<R>(execution, value)`, `Rejected<R>(execution, reason)`,
`Failed<R>(execution, failure)`, plus `execution()` and the `Reason` enum (`STALE`, `EXPIRED`,
`CANCELLED`, `DROPPED`).
