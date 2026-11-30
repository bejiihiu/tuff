# Redstone at region borders

Redstone is not offloaded. A wire update is an ordered sequence of block changes on the region thread, every
step of it visible to plugins through `BlockRedstoneEvent`, and a worker cannot legally change a block or keep
the order. So nothing in this build sends redstone work to a worker, and there is no `redstone` consumer to
configure.

What this build changes is the cost and the visibility of the path that stays on the region:

- a `BlockPhysicsEvent` is only built when a plugin actually listens for it;
- the reads of one neighbour cascade are remembered for the length of that cascade;
- the updates a region refuses because the target is outside it are counted and explained once.

None of it is a switch and none of it has a config key.

## An update that belongs to another region

Folia owns blocks per region and checks ownership per position. A neighbour update whose target is outside the
ticking region is not delivered: the target block is simply not told that its neighbour changed. The check is
not exactly at the border line. It asks whether every chunk section in a window of 25 blocks around the target
belongs to the ticking region, so a target that sits inside the region can still be refused when that window
crosses into a neighbouring region's section, and a target whose own section is another region's is always
refused. The practical result is a band of roughly 25 blocks just inside a region edge in which updates are
not delivered when the neighbouring section has a different owner. That is the ownership model, not a bug, and
it does not change here.

What changes is that the drop is no longer silent:

- it is counted, split into "another region" and "the target chunk could not answer";
- the first cross-region drop in a region writes one `WARN` line to the `Tuff/Redstone` logger with the
  position and what was dropped. The line is also limited to one per minute across the process, so a region
  that is split and re-created under churn cannot flood the log;
- every drop after that is only counted.

The same counting covers the comparator path: a comparator that sits across the border does not learn about a
container change, which is the same drop seen from the output-signal side.

If a machine stops working at a border, `/tuff compute` tells you whether the region is refusing updates and
how many. It cannot make the update cross the border; that would be a different ownership model, and this build
keeps the one Folia has.

## Physics events

`BlockPhysicsEvent` is a hot event: the server used to build it, with two block wrappers and a copy of the
block data, for every one of the neighbour updates a wire change produces - even with no plugin listening.
With no listener there is nothing to call and nothing to cancel, so the event is not built at all. With a
listener, the event is built exactly as before, with the same block, the same material and the same source
position, and cancelling it still stops the update.

The listener list is sampled once per region tick, next to the rest of the region's tick data. A plugin that
registers a listener in the middle of a tick therefore sees events from the next tick, which is the same
window the block-placement path has had for years.

## Remembering reads for one cascade

One neighbour update becomes a cascade: a lever flips, then forty-odd updates ask the same small set of
positions what is there. A wire update alone reads six to forty neighbour states through the block-signal rule
and four to twelve through the wire rule, and the next update in the same cascade asks most of them again.

The region now keeps a small map of positions it has already read for the cascade that is running. It is
opened when the cascade starts and cleared in the `finally` of the cascade loop, so:

- nothing is carried from one root update to the next, and nothing lives across a tick;
- within this region the world changes only through two doors - a normal block write, and Alternate Current's
  direct section write - and both publish the new state into the map, so a read after a write sees the write.
  A read of another region's block is not remembered at all: that block can change on another thread at any
  moment, and the read stays the race it always was;
- outside a cascade the map is not consulted, which costs one null check on the normal read path.

The map remembers at most 8192 distinct positions per cascade. When a new position would cross that line the
memo freezes: it drops what it has and answers nothing for the rest of the cascade, so every later read comes
from the world. A write to a position that is already in the map is always published, even at the limit -
otherwise a read after the write could return the state from before it.

Those numbers are measured on a model, not on a live server: four synthetic circuits (a wire ladder, a ring
clock, a static piston door and a run across a chunk border), 400 scripted passes over the circuit per run,
no chunks, no scheduler, no repeater delay and no `BlockRedstoneEvent`. On that model the memo reads the
backing map 5.6 to 8.8 times less, and the circuit state after every pass is identical with and without it.
The live number is the `cascade memo hit(s) / miss(es)` counter below, taken from a real server.

## The report line

`/tuff compute` prints one line next to the compute counters, and it also prints when the compute engine itself
failed, because redstone does not depend on it. The numbers below are illustrative, not a measurement of your
server:

```
  redstone: 1841 cascade(s), 61204 update attempt(s), 17 cross-region drop(s), 3 unloaded drop(s), 49812 physics event(s) skipped, cascade memo 221605 hit(s) / 43600 miss(es)
```

| Field | What it means |
| --- | --- |
| `cascade(s)` | root neighbour cascades, one per lever/player/piston change |
| `update attempt(s)` | updates the cascades offered; an attempt refused by the chained-update limit is still counted, and a multi update counts once, not six |
| `cross-region drop(s)` | updates refused because the target block belongs to another region |
| `unloaded drop(s)` | a collective bucket: the target chunk is gone, is not loaded to full status, or its state read came back empty |
| `physics event(s) skipped` | events that were not built because no plugin listens |
| `cascade memo hit(s) / miss(es)` | block reads answered from the cascade map / reads that went to the chunk |

The counters are cheap adders written from region threads and read from the command thread; they are not a
timer and do not claim to be one. They accumulate from server start and never reset on a tick or a reload.

A `consumers.redstone` section in `config/tuff.yml` is not a thing: there is no such consumer to
configure. The parser accepts any consumer id and the engine registers it at startup, so such a section
produces a registered consumer with zero counters that does nothing for redstone.

## What is deliberately not here

Three optimisations that sound obvious are absent, and the reasons are worth keeping:

- **Merging neighbour updates.** Every update fires `BlockPhysicsEvent` before the block reacts, and a plugin
  can cancel it. Merging two updates changes the number of events, which is observable behaviour, so the
  event count stays one per update.
- **Computing the whole wire network's power in one batch.** `BlockRedstoneEvent` lets a plugin rewrite the
  power of every wire it fires for. A batch computed ahead of the plugins would be invalidated by the first
  one that answers differently, so the wire chain is still solved in the order the game has always used.
- **Caching the wire connection mask.** The mask depends on five to thirteen neighbour states, so checking
  that a cached mask is still valid costs a full re-read - almost the price of recomputing it. The memo above
  caches reads instead, which has no validity question.

## Verifying it

Two kinds of evidence ship with the server.

The unit gate runs without a world: real wire, repeater, observer and piston states over a block map that
implements `BlockGetter`, four seeded circuits, 400 scripted passes each, compared pass by pass with and
without the memo; an event-construction count for ten thousand quiet and ten thousand loud updates; one branch
test per drop counter; and a wiring test that reads the applied sources and the patch and requires every hook
line. The memo's read and publish calls are the production methods, and the circuit fixture drives them through
the same entry points the server uses; it is still a model of the read path, not a game tick. In the source
tree it is the `TuffRedstoneTestSuite` suite, run with the rest of the server tests.

The tick-exact gate is an owner-run procedure, because a plain test thread cannot own a region: the wire reads
region data directly, and a trivial call from a test thread throws. To run it:

```bash
./gradlew :tuff-server:createPaperclipJar
java -Xms4G -Xmx4G -jar tuff-server/build/libs/tuff-paperclip-*.jar --nogui
```

with these world settings before the run:

```yaml
# config/paper-world-defaults.yml
misc:
  redstone-implementation: VANILLA
```

and in the world: `randomTickSpeed 0`, `doDaylightCycle false`, `doWeatherCycle false`, `doMobSpawning false`,
`doFireTick false`, no players (one region), and `forceload add` over the whole test plot. Build the plot out
of `setblock` commands from a fixed seed, then dump the state of a fixed list of positions every tick from a
small plugin using `RegionScheduler.runAtFixedRate` (the dump must run on the region thread; a global scheduler
thread cannot read block states). Run the same plot twice - unpatched build and this build - and diff the
dumps: repeaters, torch clocks, observer pulses, piston doors, the fifteen-block ladder and the comparator on a
chest must be byte-identical. A wire run across a region border is expected to be broken in both dumps in the
same way, and that is the check, not a failure.

Do not run this gate with `EIGENCRAFT` or with `FeatureFlags.REDSTONE_EXPERIMENTS`: the first randomises the
wire walk direction, the second consumes the world random, and neither is a parity setting.
