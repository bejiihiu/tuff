# Pathfinding

Every mob that moves asks for a path: the goal picks a target, the navigation builds a region view of the
world around the mob, and A\* walks it. Tuff runs that search on a compute worker against a snapshot of the
world and installs the result on the region at the start of the mob's next AI step. Following the path,
collisions while moving, stuck detection and timeouts never leave the region. There is nothing to enable.

## What a request does

| On the region tick | On a compute worker |
| --- | --- |
| `createPath`: the checks vanilla makes, in vanilla's order - empty targets, build height, `canUpdatePath`, a live path to the same target, world border, `EntityPathfindEvent` | - |
| admission: owning thread, owning the whole search cube, cube size, the evaluator, the engine, the snapshot budget | - |
| capture: copy the sections the search may read, capture the mob's own values, run `onPathfindingStart`/`onPathfindingDone` around the malus copy | - |
| submit and keep whatever path the mob is following | A\* over the snapshot, with an evaluator instance the search owns |
| next AI step: validate and install, or drop and search on the region | - |

The mob keeps walking the path it already had while the next one is computed. `moveTo` reports success for a
request that is still in flight, because a goal that gives up on `false` would otherwise abandon a target that
is about to have a path; `isDone()` keeps reporting the old path, so a mob without a previous path stands for
the tick or two the search takes, exactly like a mob vanilla found no path for.

Places that call `createPath` directly instead of `moveTo` go through the same funnel and offload the same way.

## The snapshot

The unit of the copy is a section, not a block and not a chunk. A section copy is kept for
`SECTION_LIFETIME_TICKS` (40) ticks and dies earlier when the region reports a block update in it, which is
the same hook that invalidates the region's path type cache. A farm of two hundred mobs standing in nine
chunks therefore pays for those nine chunks once, not two hundred times a tick, and a mob walking through
terrain pays for a section once per few ticks. Per level, `MAX_CACHED_SECTIONS` (2048) sections stay resident
and the oldest copy is dropped first; a request that would have to copy more than
`MAX_SECTIONS_PER_CAPTURE` (512) sections in one go stays on the region instead of waiting for room.

A snapshot answers what the vanilla region view answers, with one difference worth knowing: it is frozen. A
position outside the captured cube or in a chunk that was not loaded is air for a state read and `null` for
the "if loaded" read, which is exactly how `PathNavigationRegion` treats an unloaded chunk. The world border
inside the snapshot is the border at capture time.

Because the snapshot is frozen, the search cannot see a shrinking border while it runs. The live border is
checked again when the result is applied, so a path that the border invalidated is dropped rather than
followed.

## What the search reads from the mob

Nothing live. Everything an evaluator asks the entity is captured before the search leaves the region: size,
position, ground state, step height, fall distance, whether it floats, what it holds, the path type costs the
mob has (including whatever `onPathfindingStart` set, which is how a sniffer's water cost and a strider's lava
walking survive the move), and the world constants that shape the terrain. An evaluator that adjusts the costs
- the amphibious one does - adjusts the copy, so a search never mutates the mob it is searching for.

The one random source in the whole feature is the choice of start candidates for small flying mobs. It is
built on the worker from a seed taken from the mob's identity and the tick, so it is the mob's own and nobody
else's. A flying mob's start candidates can therefore differ from the ones the live source would have drawn;
paths of walkers, swimmers and amphibians do not.

The A\* itself is vanilla's, unchanged, including its node budget. The search gets its own evaluator and
finder instance, so a search on a worker and a search on a region never share the state of one run.

## When it stays on the region

An offload is only worth anything if the failure path is free, so a request that cannot be moved is searched
on the region exactly as vanilla does it, and the reason is counted:

- the engine is not running, its consumer is not registered, or the pool refused the submission;
- the call is not on the thread that owns the mob;
- the search cube touches a chunk of another region;
- the cube is wider than `MAX_RADIUS` (32) blocks;
- the evaluator is not one of the built-in ones - a plugin evaluator, or a mob specific subclass, keeps the
  state of one search in fields that cannot be rebuilt for another thread;
- the snapshot budget cannot cover the cube.

A finished result is dropped, and a synchronous search takes its place, when the mob was removed or changed
level, when the result is older than `MAX_RESULT_AGE_TICKS` (20) ticks, when the live world border no longer
contains the target, or when the node the path starts from can no longer be stood on - the last one is two
block reads and a path type, and catches the block that was placed under the mob while the search ran.

## Semantics you can notice

The result is installed one AI step after the request, so a mob that had no path of its own stands for one to
two ticks longer than vanilla would make it stand. Nothing else changes: the same goals, the same targets,
the same `EntityPathfindEvent` before the search, the same `pathfindFailures` accounting, and the same
trimming against the live world when the result is installed. A goal that is told the move was accepted
lives a tick or two longer than a goal that would have been told "no path".

## Configuration

None. The consumer id is `pathfinding`, the priority is `NORMAL`, the task type is `PATHFINDING`, at most
thirty percent of the execution capacity runs path searches concurrently, overflow is `REJECT` and there
is no queue-wait expiry - a refused request is an inline search, never a lost move.

The queue bound comes from the section. The shipped `config/tuff.yml` sets
`consumers.pathfinding.max-queued-tasks: -1`, so on a stock server only the global
`async-compute.queue.capacity` (8192) bounds pending searches. The built-in policy the consumer falls
back to when the section is absent bounds it at 256. A positive `max-queued-tasks` bounds this consumer
on top of the global queue; `-1` leaves only the global bound.

`NORMAL` is deliberate. The `LOW` priority does not reach the platform lane at all: it is always taken by the
virtual lane, which is meant for blocking work and is the wrong place for a search that burns CPU for a few
milliseconds. `NORMAL` competes on equal terms with region relief and is bounded by the consumer limits.

`config/tuff.yml` can carry a `consumers.pathfinding` section like any other consumer: it is a limit, not a
switch.

## Observability

`/tuff compute consumers` prints the block below the consumer table:

```
  pathfinding: N submitted, N applied, N stale dropped, N deduped, N superseded, N inline (N cross region, ...)
    search p50 X ms / p95 Y ms over N search(es), N us capturing / N applying on the region, N section(s) copied / N reused, N KiB captured
```

`submitted` counts the searches handed to the pool, `applied` the ones the region installed, `deduped` the
calls answered by a search already in flight for the same target, `superseded` the searches dropped because
the navigation wanted something else, `stale dropped` the results that no longer described the navigation,
and the inline block breaks the region searches down by reason. `us capturing` is the time spent copying
sections and reading the mob, `us applying` the time spent validating and installing a result; together they
are what used to be the whole search.

One thing an operator should know: the `path_finding` entry of the region profiler no longer covers an
offloaded search, because the search does not happen on that thread. The time is in this block instead.

## Parity

Two gates, both in `tuff-server`:

- the pure search, 11 994 seeded searches over ground, water, amphibious and flying terrain (6 000 walk,
  1 998 amphibious, 999 + 999 swim, 1 998 fly), compares a search over copied sections with a search over
  the same sections read live: same result, same target, same reached flag, same node sequence;
- the wiring, over a real engine and a real snapshot, compares the path the pipeline installs with the path
  the synchronous search produces for the same case, and covers the failure paths: two moves to one target in
  one tick, a removed mob, an aged result, a cross region cube, an evaluator that cannot be rebuilt, no
  engine, a stop, and a newer target replacing a search in flight.
