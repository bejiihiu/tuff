# Hoppers: the park and the region rule

A hopper that provably has nothing to do does not run its tick. A hopper that would have to touch a
container of another region does not touch it. Both decisions are made on the region, inside the tick,
and neither of them needs a compute task, a cluster, a snapshot or a queue. There is nothing to enable.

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

None. The feature is on, and the numbers it reads are the ones a server already has:
`ticks-per.hopper-transfer` and `ticks-per.hopper-check` from `spigot.yml`, through the same
`SpigotWorldConfig` the vanilla tick reads. The park does not touch `hopper-amount`,
`hopper-can-load-chunks` or the Paper hopper settings: `hopper-can-load-chunks: true` is handled by the
region rule, which refuses the foreign position either way.

## Observability

`/tuff compute consumers` prints one line under the consumer table:

```
  hopper park: N park(s) entered, N tick(s) skipped (N full, N empty), N wake-up(s) (N destination, ...), N foreign position(s) refused, N hook failure(s)
```

`tick(s) skipped` split by park is the size of the win: a farm of full hoppers over full chests should
show almost every tick skipped, a working chain almost none. The tick a hopper enters a park on is
counted in both numbers, so `tick(s) skipped` is the real total and not the total minus `park(s)`.
`wake-up(s)` breaks down by what moved - the hopper's own slots, the source, the destination, redstone,
an item that landed in it, a tick gap, a contents re-read or a rule that changed - and a wake that keeps
firing means the park is churning instead of sleeping. `foreign position(s) refused` counts positions a
hopper was not allowed to look at: the count is of refusals, so a position in another region counts
whether or not a container is actually there, and anything above zero on a single-region server is a
bug. `hook failure(s)` must stay at zero: a throw out of a block entity ticker loses the hopper with its
contents, so the hook catches everything and falls back to the vanilla tick.

## What this build does not do

The park is stage one. The cluster simulation - a group of hoppers inside one region whose transfers are
predicted ahead of time on a compute worker and applied as an ordered log of mutations - is not in this
build. Furnaces and brewing stands are not parked either: their timers are cheap, their tick has
unconditional Bukkit events, block updates and item drops, and parking them would save a fraction of
what the hopper park saves while adding a second wake channel to get wrong. A hopper facing a full
furnace does park, because the hopper is the one doing the reading.

## Parity

Two gates in `tuff-server`, both in `kz.bejiihiu.tuff.async.blockentity`:

- the farm: a chain whose sink is a double chest and whose source chest runs dry, a full hopper over a
  full chest, a full hopper over a full double chest, a full hopper over a full furnace, two sideways
  pushes into a sleeping hopper - one with the receiver ticking first, one with the pusher first - a
  hopper whose destination is in the next chunk and a hopper over air. It is ticked four hundred times
  twice, once on the vanilla body and once behind the park, and compares the serialized slots of every
  container, the cooldown class of every hopper after every ticker step (not only at the end of the
  tick, which cannot see the difference), the change notifications and the comparator notifications;
- the guards: one case per row of the tables above, one case per wake channel, a double chest whose far
  half is freed by a pull, a plugin writing through `Container#setItem` and through the Bukkit inventory
  view with no `setChanged` at all, a listener for the container search that appears under a sleeping
  hopper, a border hopper that must not move a foreign chest and the same setup one chunk over that must
  transfer.

The parity gate pins the `tickedGameTime` trap in both ticker orders: a push into a sleeping hopper gives
it a cooldown of seven when the receiver already ticked this game tick and eight when its turn is still
ahead, exactly what vanilla gives it.
