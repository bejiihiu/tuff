# Loot unpack

The first time a loot container is opened, its loot table is rolled and the result is written into the
container. Tuff rolls the table on a compute worker and finishes the unpack on the region at the container's
next access. There is nothing to enable.

## The split

`RandomizableContainer.unpackLootTable` is the only place where a loot table becomes items. Vanilla does all
of it in one call on the region thread: it resolves the table, fires the loot criteria, clears the table,
builds the loot parameters, rolls the pools and the functions, fires `LootGenerateEvent`, and lays the stacks
out over the empty slots.

The roll is the expensive half. It constructs items, walks the pools, and runs functions such as
`minecraft:enchant_randomly` and `minecraft:enchant_with_levels` that scan a registry per item. The rest is a
handful of slot writes and one event call.

| On the region | On a compute worker |
| --- | --- |
| `tryUnpack`: decide, snapshot the empty slots and the contents, build the parameters, submit | - |
| - | `getRandomItems`: the roll, from `RandomSource.create(seed)` |
| - | `placeRolledItems`: vanilla's own slot selection, splitting, shuffling and placement into a scratch container |
| the next access: verify, fire the criteria, clear the table, fire `LootGenerateEvent`, write the planned stacks, mark changed, refresh the open menus through their own broadcast | - |

`LootTable.placeRolledItems` is the tail of `fill` extracted, not copied: `fill` now calls it, so the region
and the worker run the same placement code. The roll and the placement are separated by exactly the event,
which must run on the region because it is plugin code.

## What the worker may read

The loot API has no level-free entry point: `LootParams` carries a level, `LootContext.Builder.create` asks it
for the server, and the stack splitter asks it for the world's enabled features. What the worker may read
from that level is therefore decided by the table, and Tuff checks the table before it submits:

- the declared parameter set may not require anything except `ORIGIN`, and must allow it;
- the serialized table may not mention a construct that reads the world or an entity - structure search
  (`minecraft:exploration_map`), block state lookups (`minecraft:location_check`, `minecraft:match_block`,
  `minecraft:block_state_property`), weather and time, entity and damage source properties, `minecraft:dynamic`
  drops, the functions that read the looting entity (`minecraft:apply_bonus`,
  `minecraft:random_chance_with_looting`, `minecraft:enchanted_count_increase`), and any reference to another
  table;
- no context key other than the origin may appear - `entity`, `target`, `tool`, `block_entity`, `block_state`,
  `damage_source`, `explosion_radius` and their siblings.

A table that fails any of them is unpacked inline, and the reason is counted. On the vanilla data pack, 23 of
the 29 chest tables pass and six stay inline: `abandoned_camp_common_chest`, `abandoned_camp_secret_chest`,
`abandoned_mineshaft`, `shipwreck_map`, `underwater_ruin_big` and `underwater_ruin_small`.

The opener is never part of the snapshot. Vanilla adds `THIS_ENTITY` when a player opens a container; a table
that could read it is refused above, so the roll cannot tell the difference, and no player object reaches a
worker.

## The next access

The roll is applied by the next access to the container, which for an open menu is its own next broadcast:
`broadcastChanges` reads every slot, and the read of slot 0 drives the unpack. That is the whole user
visible behaviour:

- a read either applies a finished roll or rolls inline, so a hopper, a comparator, `isEmpty` and the
  client's slot updates all get vanilla's answer at the moment they ask. No reader ever sees a container
  that is still generating, and an open chest is never empty for a tick while it waits for the pool;
- the region never waits for the pool. There is no timeout, no spin and no blocked tick thread, so a
  container open costs a tick the same snapshot it costs vanilla, plus a few microseconds of submission
  instead of the roll.

The alternative - holding the open until the roll lands - was rejected. Its cost is a block on the region
thread for as long as the pool needs, and that has no bound: with the virtual lane busy the roll can wait
for any length of time, and the region would be holding a tick while it does. The behaviour that ships is
the one the tests pin: the open returns without the roll, and the first read afterwards either applies it
or answers from the vanilla path.

## Exactly once

| Situation | What happens |
| --- | --- |
| A second access while the roll is still running | It unpacks inline and invalidates the pending submission; the roll is dropped when it lands |
| A second player opens the same container in the same tick | Same: the in-flight state turns the second open into the inline unpack |
| A hopper pulls in the same tick | Its read is the second access, so it unpacks inline |
| Reopening an unpacked container | There is no table left, so nothing is submitted and nothing is rolled |
| The registry is reloaded between the submission and the apply | The apply resolves the table again and compares by identity; a different instance drops the roll and the inline path rolls the new table |
| The container contents moved between the snapshot and the apply | The empty slots no longer match the plan, so the roll is dropped |
| The table or the seed changed | The apply compares both before it touches the container |
| `LootGenerateEvent` replaced the loot | The plan describes the old list, so the region rolls the same table from the same seed once more to leave the random where vanilla leaves it, and places the event's list |
| `LootGenerateEvent` was cancelled | The table is cleared, nothing is placed, exactly like vanilla |

A dropped roll is counted; the vanilla path then does what it would have done without Tuff.

## What is not moved

Paper's loot replenishment owns whole fills: with `lootables.auto-replenish: true` the table stays attached
after the fill and the seed is reset to `0`, which vanilla reads as "roll with the level random". A container
in that mode is unpacked inline and the reason is counted. The same goes for a container whose seed is `0`
for any other reason, for a container without a level, for a decorated pot (which is a loot container but not
a block entity that can carry the per container state), and for a table the scan refused.

## Metrics

`/tuff compute consumers` prints the counters under the consumer table:

```
  loot unpack: N submitted, N applied, N inline (N no player, N in flight, ...), N stale dropped, N cancelled, N replayed, N failed
    N us on the region, N us in N roll(s), N us average per roll
```

`applied` against `submitted` is the hit rate; `inline` is broken down by reason so a fallback is never
silent; `on the region` against `in roll(s)` is where the time went.

## Configuration

None. The consumer id is `loot-unpack`, the priority is `LOW` (the virtual lane), the task type is `CUSTOM`,
at most half of the execution capacity runs loot rolls concurrently, and the queue is bounded at 512 rolls
with `REJECT` overflow - a refused roll is an inline unpack, never a lost fill. `config/tuff.yml` can carry a
`consumers.loot-unpack` section like any other consumer, and it is a limit, not a switch.

## Verification

Two suites cover the path, both against the loaded vanilla data pack:

- `TuffLootTestSuite` - the fast gate. A thousand seeds are rolled twice, once by `LootTable.fill` and once
  by the offloaded path, and the two containers are compared as serialized NBT: slot order, counts and
  every component. The same suite covers the two opens in one tick, the hopper in the same tick, the
  reopen, the reload between submission and apply, and the tables that must stay inline.
- `TuffLootSoakTestSuite` - the same comparison over ten thousand seeds, in a JVM of its own. It is a
  normal suite and runs with the rest of the build; to run it alone:
  `gradlew :tuff-server:test --init-script <narrow> -PtuffSuites=kz.bejiihiu.tuff.async.loot.TuffLootSoakTestSuite`.

