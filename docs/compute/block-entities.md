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

Everything that could make vanilla do work instead is refused before the hopper is allowed to sleep:

- the hopper is on a cooldown - the countdown is state vanilla would still advance;
- the hopper is switched off by redstone - it is not ticked at all, and being switched on is a block
  update;
- the hopper holds a loot table - reading its state unpacks the whole table;
- a plugin listens for `HopperInventorySearchEvent` - it may hand vanilla a container that is not the
  block at that position;
- the destination is not a block entity container - a composter has no block entity to be notified, and
  an entity container (a hopper minecart) costs an entity lookup and the level random;
- the source is not a block entity container - a hopper over air reads item entities every tick, and an
  item above the lid never calls `entityInside`, so that hopper has no complete wake signal;
- `ticks-per.hopper-check` is above one - vanilla already puts the hopper to sleep on its own cooldown,
  and a park would move the tick at which it looks again.

## What wakes a parked hopper

The region records the positions whose contents changed (`Level.blockEntityChanged`) and the positions
whose block changed (`LevelChunk.setBlockState`) and keeps them for the tick that is running and the
tick after it. A parked hopper looks at the three positions it depends on - its own, its destination
and its source - and runs its vanilla tick in the tick it notices.

Two ticks of history, not one, because a hopper that already had its turn in a tick must still see a
change made later in that same tick: the hopper above pushes down into a sleeping hopper after that
hopper's turn has passed, and without the second tick it would never learn about the item.

Every inventory mutation in the game funnels through `Level.blockEntityChanged` - a hopper pushing or
pulling, a player moving an item in a menu, a double chest writing both halves, a loot table being
unpacked - so there is no mutation that can miss this. An item dropped into the hopper block wakes it
from `entityInside` before the hopper's own tick would run.

A hopper that was not ticked for a whole region tick - its chunk stopped being a ticking chunk, or the
region was rebuilt - wakes and revalidates, because the change list it would have read is gone by then.

## Two values that stop matching vanilla

Neither is observable by a player, a comparator or another hopper:

- `cooldownTime` stops counting down while the hopper sleeps. Only "above zero" matters to vanilla, and
  both paths agree on that; the raw value is what `/data get block` would show.
- `tickedGameTime` stops advancing. It is written on every vanilla tick and read in one place:
  `tryMoveInItem` compares the receiver's value against the pusher's to give a receiver that already
  ticked this game tick one tick less cooldown. A frozen receiver would lose that tick forever and every
  transfer into it would be one tick slower, so the comparison asks for "now" when the hopper is asleep.
  That is exactly what vanilla would have written on every tick it slept through.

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

Consequences worth knowing:

- a hopper whose destination is in another region does not push into it. It keeps ticking; nothing is
  lost, the items stay in the hopper;
- the block state at the search position is still read before the refusal, exactly as vanilla reads it,
  and it is an immutable value;
- the source of a hopper is in the hopper's own chunk by construction, so the pull side is not affected;
- an entity container (a hopper minecart) at a border is not covered: that read happens inside
  `getEntitiesOfClass`, which throws for a foreign area in vanilla as well and is left alone here.

## Configuration

None. The feature is on, and the numbers it reads are the ones a server already has:
`ticks-per.hopper-transfer` and `ticks-per.hopper-check` from `spigot.yml`, through the same
`SpigotWorldConfig` the vanilla tick reads. The park does not touch `hopper-amount`,
`hopper-can-load-chunks` or the Paper hopper settings: `hopper-can-load-chunks: true` is handled by the
region rule, which refuses the foreign container either way.

## Observability

`/tuff compute consumers` prints one line under the consumer table:

```
  hopper park: N park(s) entered, N tick(s) skipped (N full, N empty), N wake-up(s) (N destination, ...), N foreign container(s) refused, N hook failure(s)
```

`tick(s) skipped` split by park is the size of the win: a farm of full hoppers over full chests should
show almost every tick skipped, a working chain almost none. `wake-up(s)` breaks down by what moved -
the hopper's own slots, the source, the destination, redstone, an item that landed in it, or a tick gap
- and a wake that keeps firing means the park is churning instead of sleeping. `foreign container(s)
refused` counts reads the region rule refused; anything but zero on a server with hoppers at region
borders means the rule is doing its job, and the same counter above zero with a single region is a bug.
`hook failure(s)` must stay at zero: a throw out of a block entity ticker loses the hopper with its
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

- the farm: a chain over a chest that runs dry, a full hopper over a full chest, a full hopper over a
  full furnace, a hopper pushing sideways into a sleeping hopper, a hopper whose destination is in the
  next chunk, and a hopper over air, ticked four hundred times twice - once on the vanilla body and once
  behind the park - comparing the serialized slots of every container, the cooldown class of every
  hopper, the change notifications and the comparator notifications after every tick;
- the guards: one case per row of the tables above, plus one case per wake channel, plus a border
  hopper that must not move a foreign chest and the same setup one chunk over that must transfer.

The parity gate also pins the `tickedGameTime` trap: the sideways push into a sleeping hopper gives it a
cooldown of seven, not eight.
