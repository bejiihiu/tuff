# Hoppers: the park, the region rule and the cluster timeline

A hopper that provably has nothing to do does not run its tick. A hopper that would have to touch a
container of another region does not touch it. A chain of hoppers inside one region can be simulated
ahead on a compute worker and applied as an ordered log of mutations, but only while the region is
overrunning and asks for relief. All three decisions are made on the region, and there is nothing to
enable.

## What a hopper tick costs, and what is left of it

Vanilla's hopper tick is a container lookup and a slot scan per hopper per tick: read the five slots of
the hopper, resolve the container in front of it, ask whether that container is full, and if neither
half has anything to do, write a cooldown and move on. Paper already splits the expensive half - a full
hopper with a full destination never reaches the pull - but the reads still happen, on every hopper, on
every tick, on a farm where nothing changes for minutes.

Two shapes of that tick are provably no-ops, so the tick body is skipped entirely:

| Park | Condition | Why vanilla does nothing |
| --- | --- | --- |
| full | every slot holds a full stack, the block in front of the hopper is a block entity container and it is full | `ejectItems` reads the destination and returns `false`, the pull is not reached because the hopper is full |
| empty | the hopper is empty and the block entity container above it is empty | the hopper emits nothing and every slot of the pull loop fails |

What a parked hopper does not skip: its ticker is still called by the region (so the region profiler
timer and the ticking-chunk check still happen), the block entity is still saved, and the comparator
still reads the slots it has. Only the body is gone.

Everything that could make vanilla do work instead is refused before the hopper is allowed to sleep, and
the same checks run again on every parked tick so a plugin or a config reload cannot slip under a
sleeping hopper:

- the hopper is on a cooldown - the countdown is state vanilla would still advance;
- the hopper is switched off by redstone - it is not ticked at all, and being switched on is a block
  update;
- the hopper holds a loot table - reading its state unpacks the whole table (an empty hopper's source
  container is a loot container too, and `isEmpty()` on one unpacks it; vanilla would unpack it in the
  same tick, so the park only moves that work, it does not add or drop it);
- a plugin listens for `HopperInventorySearchEvent` - it may hand vanilla a container that is not the
  block at that position, and it gets that event on every tick a hopper looks for a container;
- the destination is not a block entity container - a composter has no block entity to be notified, and
  an entity container (a hopper minecart) costs an entity lookup and the level random;
- the source is not a block entity container - a hopper over air reads item entities every tick, and an
  item above the lid never calls `entityInside`, so that hopper has no complete wake signal;
- `ticks-per.hopper-check` is above one - vanilla already puts the hopper to sleep on its own cooldown,
  and a park would move the tick at which it looks again.

## What wakes a parked hopper

The region records the positions whose contents changed (`Level.blockEntityChanged`) and the positions
whose block changed (`LevelChunk.setBlockState`) and keeps them for the tick that is running and the
tick after it. A parked hopper looks at four things and runs its vanilla tick in the tick it notices
any of them:

- its own position and its own slots. Most mutations go through `setChanged` and land in the change
  list - a hopper pushing or pulling, a player moving an item in a menu, a loot table being unpacked -
  but not all of them do: `HopperBlockEntity.setItem` is overridden without `setChanged`, and
  `CraftInventory#setItem` does not add one, so a sorting plugin writing through `Container#setItem` or
  through `Bukkit.getInventory()` moves an item with no notification at all. That is why the slot state
  itself is re-read on every parked tick: five slot reads, against the container lookup, the is-full
  scan and the pull loop vanilla would have run;
- the destination (or the source for an empty hopper), plus the other half of a connected chest:
  `hopperPull` marks only the half it took from, so a double chest needs both positions;
- a block change on any of those positions, which is how a redstone switch, a placed or broken chest and
  a facing change arrive;
- the rules: a loot table attached while the hopper slept, a `ticks-per.hopper-check` above one, or a
  plugin registering a listener for the container search. Those are re-checked on every parked tick, not
  only when the park starts, because a plugin or a config reload can change them under a sleeping hopper.

Two ticks of history, not one, because a hopper that already had its turn in a tick must still see a
change made later in that same tick: the hopper above pushes down into a sleeping hopper after that
hopper's turn has passed, and without the second tick it would never learn about the item.

An item dropped into the hopper block wakes the hopper from `entityInside` before the hopper's own tick
would run.

A hopper that was not ticked for a whole region tick - its chunk stopped being a ticking chunk, or the
region was rebuilt - wakes and revalidates, because the change list it would have read is gone by then.

## The two fields an idle tick writes

A parked tick writes exactly what vanilla writes on a tick where nothing moves: `cooldownTime` is reset
to zero (vanilla decrements, then resets it because it is not on a cooldown) and `tickedGameTime` moves
to now. The second one is not cosmetic. `tryMoveInItem` compares the receiver's `tickedGameTime`
against the pusher's to give a receiver that already ticked this game tick one tick less cooldown, so a
frozen value would make every transfer into a sleeping hopper one tick slower - but only when the
pusher's turn comes first, which is exactly the ticker order a farm built in one direction has. Writing
the two fields makes the answer vanilla's at any order, and it also means the two values save and load
the same way.

`/data get block` on a sleeping hopper therefore shows a normal idle tick: `TransferCooldown: 0`.

## The region rule

Folia guards block writes per position, but a container is an object: `Level.getBlockEntity` checks the
class of the thread and not whether the position belongs to it, and no container in
`world/inventory` or `world/level/block/entity` has an ownership check. A hopper at a region border
could therefore take the chest of the neighbouring region, mutate its slots from the wrong thread, and
leave that region's comparator never notified - `Level.updateNeighbourForOutputSignal` filters by
ownership, so the update is dropped silently. That is an upstream bug, not one this build introduces.

A hopper now resolves a container only when the container's chunk belongs to the region that is
ticking; otherwise the read is refused, counted, and the hopper behaves as if there were no container
there. A chest half is checked together with its partner, because a double chest is read through both
block entities.

The rule is the hopper's: it sits in the two places a hopper resolves a container, not in the shared
`getContainerAt` helper, so a dropper and a crafter keep exactly the behaviour they had - they still
read a container across the border, with the same pre-existing thread-safety hole this rule closes for
hoppers only.

Consequences worth knowing:

- a hopper whose destination is in another region does not push into it. It keeps ticking; nothing is
  lost, the items stay in the hopper, and `foreign position(s) refused` counts the decisions;
- the block state at the search position is still read before the refusal, exactly as vanilla reads it,
  and it is an immutable value;
- the source of a hopper is in the hopper's own chunk in X and Z, so the pull side is only refused for
  one case: a double chest that spans the border, where the far half is another region's;
- a refused position does not fire `HopperInventorySearchEvent`: vanilla would announce the container it
  found, and there is no container to announce because the lookup stopped before reading it. A plugin
  that listens for that event and looks at a border position sees one event fewer, not a `null`
  inventory;
- an entity container (a hopper minecart) at a border is not covered. `Level.getEntitiesOfClass` has no
  ownership check of its own (unlike `Level.getEntities`), but the guard refuses the position before the
  entity fallback is reached, so a hopper never gets that far; a dropper can, and did before this build.

## Configuration

The park has no key: it is on, and the numbers it reads are the ones a server already has:
`ticks-per.hopper-transfer` and `ticks-per.hopper-check` from `spigot.yml`, through the same
`SpigotWorldConfig` the vanilla tick reads. The park does not touch `hopper-amount`,
`hopper-can-load-chunks` or the Paper hopper settings: `hopper-can-load-chunks: true` is handled by the
region rule, which refuses the foreign position either way.

The cluster planner has one knob and no switch: a `consumers.block-entities` section in `config/tuff.yml`
overrides its built-in policy (a fifth of the execution capacity, weight 0.5, 64 queued plans, `REJECT`
overflow and no expiry). It cannot be turned off from the configuration; the trigger opens windows and the
unit plans inside them.

## Observability

`/tuff compute consumers` prints two lines under the consumer table:

```
  hopper park: N park(s) entered, N tick(s) skipped (N full, N empty), N wake-up(s) (N destination, ...), N foreign position(s) refused, N hook failure(s)
  hopper clusters: N cluster(s) seen, N simulated, N refused (N mismatch, ...), N plan tick(s) / N log entrie(s) applied, N hopper tick(s) saved, N ns fingerprint over N check(s), N relief window(s) used, N hook failure(s)
```

`tick(s) skipped` split by park is the size of the win: a farm of full hoppers over full chests should
show almost every tick skipped, a working chain almost none. The tick a hopper enters a park on is
counted in both numbers, so `tick(s) skipped` is the real total and not the total minus `park(s)`.
`wake-up(s)` breaks down by what moved - the hopper's own slots, the source, the destination, a
cooldown, a redstone-disabled hopper, an item that landed in it, a tick gap, a contents re-read or a rule
that changed - and a wake that keeps firing means the park is churning instead of sleeping.
`foreign position(s) refused` counts positions a hopper was not allowed to look at: the count is of
refusals, so a position in another region counts whether or not a container is actually there, and
anything above zero on a single-region server is a bug.

For the cluster line, `cluster(s) seen` is what discovery built, `simulated` is how many produced a
plan, and `refused` is split by the reasons above. `plan tick(s)` counts applied offsets and
`log entrie(s)` counts the mutations inside them; `hopper tick(s) saved` is the number of member tick
bodies that were skipped, which is the size of the win. `relief window(s) used` counts windows where
the unit actually planned at least one cluster.

`hook failure(s)` must stay at zero in both lines: a throw out of a block entity ticker loses the
hopper with its contents, so the hooks catch everything and fall back to the vanilla body.

## Cluster simulation

A cluster is a set of active hoppers that are connected through the containers they read or write: a
hopper pushing into another hopper, two hoppers under the same chest and a hopper pulling from a
hopper above it all end up in the same group. Only three container kinds are accepted - chests,
barrels and hoppers - because their slot rules are flat and `setChanged` is the only observable side
effect a transfer has. A furnace, a brewing stand, a composter and an entity container all tick or
filter on their own, so a hopper that touches one stays on the vanilla body.

Discovery runs when the region relief trigger opens a window. A dropped cluster - a failed check, a
partial apply, a rebuilt region - only marks the region dirty; the rebuild happens at the next
discovery, and that is the next window, not the next tick. Discovery rejects a cluster if any member
or container is outside the region (the per-position rule plus the chunk cube of the whole group), if a
comparator or an observer is next to a container, if a member holds a loot table or
`ticks-per.hopper-check` is above one, or if a plugin listens for a hopper move or a container search.
A cluster rejected at discovery is not retried until the next window; its members run vanilla and the
reason is counted once per window. A capture that fails after discovery - a snapshot that no longer
matches, a foreign or loot container, a refused submission - is retried on the next tick while the
window stays open, and each failed attempt counts one refusal.

## Snapshot and fingerprint

The snapshot is an immutable copy of the five hopper slots, the slots of every container (both halves
of a double chest as one 54-slot compound), each member's cooldown, ticked time, facing, enabled bit
and max stack, and the four config values the transfer reads. No live container, block entity or
level crosses to the worker.

The fingerprint is not a hash over every slot. A full-slot hash costs about as much as the vanilla
tick it is supposed to replace, so it would pay for itself twice. Instead every position the model
reads keeps a monotonic per-position epoch: the region increments it in the same notification that
the park already uses (`Level.blockEntityChanged` and `LevelChunk.setBlockState`), the snapshot
records the epoch of each read position, and the apply compares them. The watched set is exactly the
members, the containers (both halves), and the block above each member; a block placed at any of
those positions, a chest split, a redstone toggle or a player menu write increments one of them and
invalidates the plan.

A chunk epoch would be cheaper by a few entries but it would also fire on unrelated builds in the
same chunk; the per-position epoch is the same notification stream narrowed to the positions that
can change the answer. The comparator and observer check is repeated at every apply, so placing one
during a horizon also invalidates the plan. The fingerprint also re-checks the member identity and
its index in the ticker list, the redstone bit, the facing, the max stack, the container shapes and
the config, so a reordered or rebuilt region cannot be applied.

## Ordered mutation log

The worker returns one list of mutations per tick for a horizon of twenty ticks. The operations are
slot write, count write, hopper state write and a container change notification. The list is in
vanilla's own order, which matters because a hopper that writes into another hopper is followed by the
receiver reading that write in the same tick: a per-member end state would lose the value the receiver
passed on. The region applies the log of one tick in the tick of the cluster's first member, then the
other members skip their bodies for that tick. Each item operation carries the stack it expects, so a
write that would land on an unknown stack is refused before it happens. An applied offset is never
replayed; a plan is dropped as a whole on a fingerprint mismatch.

## Relief unit

The planner is a real `ReliefUnit` on the region relief trigger, the first registered work unit. The
trigger opens a window when a region keeps overrunning; the unit captures the clusters of that region
and submits their horizons under the `block-entities` consumer at `NORMAL` priority, with at most a fifth
of the execution capacity, weight 0.5, 64 queued plans, `REJECT` overflow and no expiry. While a plan is
computed the cluster is frozen, and one offset is applied per region tick afterwards; a new plan is
captured when the horizon runs out and the window is still open.

The unit itself is registered while the compute engine starts; the consumer id is registered on the
first plan submission - or at start, if the operator added a `consumers.block-entities` section, because
a configured override is registered with the engine - so `/tuff compute consumers` does not list
`block-entities` on a server where no window ever planned a cluster.

The production guarantee is parity at the end of the horizon, not tick by tick: a submitted plan cannot
come back before the next tick, and a frozen cluster skips its member bodies until it does. The parity
suite is synchronous, so it can compare every tick - that is a property of the test submitter, not a
promise of the server.

A calm region does not capture a cluster at all. Computing a horizon on the region would cost more
than the vanilla tick it replaces, and there is no relief to spend it on: the path is a way to shed
work when a region is behind, not a second implementation that runs all the time. Closing the window
stops new captures; work already submitted is still applied after its own fingerprint check.

Only the timeline is gated by the window. The park above is independent of it and runs on every tick of
every hopper it admits, whether or not any region ever overruns.

## Durability and the inline reasons

Items are never created or destroyed. The four checks are: the fingerprint before any offset, the
per-operation stack precondition, the fact that a prefix of a log is a reachable earlier vanilla
state (each transfer is minus n at one side and plus n at the other in the same log), and the rule
that a partial apply skips the rest of the tick instead of replaying a half-moved world.

A cluster is refused, and the reason is counted, on: a changed watched position or member (mismatch),
a foreign region or border (foreign), a plugin listener (plugin), a loot table (loot), `hopper-check`
above one (hopper check), a member that stopped ticking or a removed block entity (chunk unload), a
rebuilt region (region), a comparator or observer (observed), the size budget (budget), an item
precondition (apply mismatch) and a missing engine or a refused submission (no engine).

A refusal at capture or apply returns the members to their vanilla body for that tick and the cluster
tries again on the next one while the window stays open. A refused submission is the one case with no
vanilla body on the attempt tick: the members skip that tick, the cluster has no plan, and it retries
on the next tick as well.

Furnaces and brewing stands stay on the vanilla body. Their tick has three unconditional Bukkit
events, a block update for `LIT` or `HAS_BOTTLE`, item drops on remainders and a loot context for the
speed multiplier, so they are not a good fit for a cluster in this stage. A hopper facing a full
furnace is not a cluster member either, because the furnace is not one of the three accepted
containers; the hopper still runs vanilla and still parks when the furnace input is full.

## Parity

Three gates in `tuff-server`, all in `kz.bejiihiu.tuff.async.blockentity`:

- the park farm: a chain whose sink is a double chest and whose source chest runs dry, a full hopper over
  a full chest, a full hopper over a full double chest, a full hopper over a full furnace, two sideways
  pushes into a sleeping hopper - one with the receiver ticking first, one with the pusher first - a
  hopper whose destination is in the next chunk and a hopper over air. It is ticked four hundred times
  twice, once on the vanilla body and once behind the park, and compares the serialized slots of every
  container, the cooldown class of every hopper after every ticker step, the change notifications and the
  comparator notifications;
- the park guards: one case per row of the tables above, one case per wake channel, a double chest whose
  far half is freed by a pull, a plugin writing through `Container#setItem` and through the Bukkit
  inventory view with no `setChanged` at all, a listener for the container search that appears under a
  sleeping hopper, a border hopper that must not move a foreign chest and the same setup one chunk over
  that must transfer;
- the cluster farm: a draining chain, a loop of two hoppers pushing into each other and a hopper draining
  its source into a sink, ticked twice over forty to sixty ticks. A relief window opens after the first
  tick, so the plan covers every later tick; the synchronous test submitter removes the production
  latency, which is why the gate can compare every tick while the production guarantee is the end of a
  horizon. The gate compares the serialized slots of every container and the item total, and asserts
  that at least one offset was applied and at least one member tick was skipped;
- the cluster durability matrix: two hoppers draining one chest, a player insert between the snapshot
  and the apply, a member removed mid-flight, a container search listener, a loot table and a cluster
  straddling the region cube. Each case asserts that the cluster stayed on the safe path and that the
  item total did not move (except for the inserted item, which is still there).

Parity numbers from the cluster gate: the draining chain ends sixty ticks with 11 640 serialized bytes
and three items over 59 applied offsets and 233 mutations; the loop ends forty ticks with 25 360 bytes
and thirty items over 39 offsets and 126 mutations; the drain ends forty ticks with 5 400 bytes and two
items over 39 offsets and 56 mutations. Zero mismatches in all three.

Those are numbers from the synchronous gate, not from a farm. This build's smoke run printed the unit
registration (`1 work unit (block-entities)`) and `0 window(s)` / `0 cluster(s)`, because a server that
never overruns never opens a window. A live `simulated` count and a live mismatch count are owner-run;
see [Region relief](region-relief.md#metrics) for what the line prints.

The park parity gate pins the `tickedGameTime` trap in both ticker orders: a push into a sleeping hopper
gives it a cooldown of seven when the receiver already ticked this game tick and eight when its turn is
still ahead, exactly what vanilla gives it.

## What this build does not do

The cluster path is deliberately narrow. It does not take a hopper that reads item entities from the
world, a furnace, a brewing stand, a composter or an entity container; it does not model redstone or a
comparator; it does not claim a container that is observed; and it does not run while the region is
calm. Those are not missing pieces of the cluster - each one is a case where the model cannot prove
the outcome, so the vanilla tick is the correct answer.
