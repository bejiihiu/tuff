# Entity tracking

The server tracker tells every player what it can see: an entity appears, moves, changes its synched
values and finally disappears. Vanilla does all of that on the region thread, one entity at a time, and
that is where this page starts.

## What the region actually pays for

For one tracker tick of one region, vanilla walks every tracked entity in insertion order and, per
entity:

1. decides whether its viewers have to be told anything this tick: a forced resync, a pending sync, the
   entity's update interval, or dirty synched values;
2. builds the packets of the tick - a movement packet or an absolute position sync, a motion packet, the
   synched data packet, a head rotation;
3. sends each of them through the connection of every viewer.

Step 3 is a queue insert per pair of entity and viewer, and it cannot leave the region: the order of a
connection's packets is the order the region calls `send`. But steps 1 and 2 are arithmetic over values
the region can copy out, and they are the part that scales with entities rather than with connections.

That is the split. The tracker captures the entity's state, a compute worker turns it into the packets of
the tick, and the region sends them in the entity's slot on the next tick.

## What moves and what stays

| Step | Where |
| --- | --- |
| Visibility: who may see the entity at all | region, always |
| Spawn, removal, the tracking event | region, always |
| Passengers, item frames and their maps | region, always |
| New minecarts and their lerp steps | region, always |
| Attribute sync and velocity sync | region, always |
| The movement decision, the delta encoding, the synched data packet, the head rotation | worker |
| `connection.send`, the order of the wire, the plugin hooks around it | region, always |

A packet descriptor is not bytes. The network pipeline already encodes packets on the connection's event
loop, and the bytes of one packet are not shareable between players: the synched data packet starts a
thread local item obfuscation session and every component is encoded for the connection's adventure
locale. A worker that produced bytes would encode twice and would have to know which player it encodes
for. Packet objects hold values copied from primitives and from immutable records, so one plan can be
sent to any number of connections as it is.

## The pipeline slot

One slot per tracked entity, not a queue.

- On tick `T` the region applies the plan captured on `T-1`, then captures the state of `T` and hands it
  to the `entity-tracking` consumer.
- While a capture is in flight the entity runs vanilla's own block: a second plan for the same entity
  would describe a tick that no longer exists.
- A plan that cannot be applied is dropped, and that tick runs the vanilla block instead.

Applying one tick late is not a desync: the client interpolates, the update interval is three ticks by
default, and the relative deltas are measured against a base that only moves when a packet actually left.

There is no sequence number and no reorder buffer. Order on a connection is the order the region calls
`send`, and the region applies plans in the order it iterates its tracked entities, so a plan cannot
overtake another one. A plan that misses its slot is replaced by the inline block in the same slot, which
keeps the vanilla packet in the vanilla position of that entity's stream.

## The two invariants that make it safe

**The dirty flags are not consumed by the capture.** `SynchedEntityData.packDirty()` hands the values out
and clears the flags in the same call, which is fine when the packet is built two lines later and fatal
when the values go to a worker that may never answer. The capture uses `peekDirty()`, which keeps the
flags, and the region calls `clearDirty(captured)` only after the data packet was actually sent. Each
dirty value carries a stamp, so a value that was written again while the plan was in flight keeps its
newer stamp and stays dirty - it is never erased by a late clear.

**The tracker state moves only with the packets.** The base of the relative position codec, the last sent
rotation, the movement, the update counter, the teleport delay and the ground flag describe what the
client holds. They live in the plan's `NextState` and are adopted by the region strictly after the
packets were handed to the connections, and only when the plan was not stale. A plan that moved the base
and then died would leave the next delta relative to a position the client never received.

## When the tick stays on the region

Every refusal is an ordinary tick of vanilla's block, counted by reason:

| Reason | Why it cannot leave |
| --- | --- |
| no viewers | the packets of this tick would have no destination; nothing is measured, only state advances |
| entity kind | a passenger clears interpolation state, an item frame ticks map data, a new minecart owns its lerp steps, a hard colliding entity keeps its mandatory absolute sync |
| attributes | the attribute packet must keep its place between the data packet and the head rotation, and the collection it comes from is live |
| velocity | `PlayerVelocityEvent` is a plugin event and runs where the entity runs |
| nothing to send | the decision block would send nothing, so there is nothing to plan |
| awaiting | the previous plan is still being computed |
| rejected | the queue refused the capture, or there is no engine |
| failed | the pool could not produce the plan |
| stale | the plan arrived but cannot be applied |

A plan is stale when the entity is removed, when it is no longer in this level, when its update counter
moved, when a viewer started tracking after the capture (a relative delta cannot place a viewer that just
received the spawn), or when it is older than three ticks. A stale plan costs one coalesced update, never
a wrong one.

## The counters

`/tuff compute consumers` prints two lines after the consumer table:

```
  entity tracking: N capture(s), N applied, N inline (N ...), N awaiting, N stale (N ...), N rejected, N failed
    N descriptor(s) built off the region, N packet(s), N ns per plan on average, N ns moved off the region
```

`capture(s)` is how many entity ticks left the region, `applied` how many of them came back as packets,
and the inline breakdown says why the rest stayed. `descriptor(s)` counts the captures and plans built off
the region, `packet(s)` the packets those plans carried, and the last two numbers are the wall time the
workers spent planning - which is the work the region no longer does.

The block appears when the compute engine is running, next to the container, loot, pathfinding and hopper
blocks.

## What to expect

- A healthy pool answers within one tick, so nearly every capture is applied and `inline` is mostly
  `nothing to send` and `no viewers`.
- Under load the queue refuses instead of growing, and refused captures simply run inline. A refusal is
  cheaper than a plan that arrives after the entity moved again.
- A slow pool coalesces movement: the plan of the tick that was lost and the state of the tick after it
  end up in one packet. The client reaches the same place, one packet later and with one fewer packet.
- Nothing in this path is configurable or switchable. There is one mode, and the failure path is the
  vanilla block.

## Gates

`TuffTrackingTestSuite` runs four gates:

- the planner against hand-computed cases and ten thousand random states, including the property that a
  relative delta decodes to the position it describes against the base the client holds;
- fifty viewers and five hundred entities, twenty ticks, with movement, teleports, data changes and
  removals, comparing the whole per connection, per entity packet stream against the inline reference;
- a run with viewers joining and leaving and a radius that makes visibility change, checking that the
  tracker ends in the same state and that no connection is ever told about an entity it does not track;
- the degraded pools: one that loses every plan and one that never answers, both of which must leave
  every connection consistent and send the data inline.

The dirty capture has its own gate on the real `SynchedEntityData`: a dropped capture is captured again,
a value written between the capture and the clear survives, and an item stack is copied at capture time.

The numbers of the parity gate, on a two worker pool:

```
planner: 10000 states, 24618 packet(s), 6130 with a position, 1886 absolute, 0 violations
parity:  50 viewer(s), 500 entity(s), 20 tick(s), 355212 packet(s) per viewer side,
         3759 plan(s) applied off the region, 0 stale, 6506100 ns moved off the region
```

That is 355 212 packets on each side of the comparison and no difference in any of them, and about
1.7 µs of packet assembly per plan that the region no longer does - roughly 0.33 ms per tracker tick for
that world. The figure is the worker time of the plan, which is exactly the work that left the region;
the capture the region still pays is not subtracted from it.

## What a viewer cannot tell

- The packets about one entity are the packets vanilla would have sent, in the same order, with the same
  values. The tick they were sent in is the next one.
- A viewer that starts tracking an entity is never handed a relative delta: the plan of that tick is
  dropped and the region sends the absolute sync a new viewer needs.
- An entity that is removed, or whose plan misses its slot, loses the updates that were coalesced into
  the next one and then gets the removal, which is the last word about it.
