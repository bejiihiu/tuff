# Entity tracking

The server tracker tells every player what it can see: an entity appears, moves, changes its synched
values and finally disappears. Vanilla does all of that on the region thread, one entity at a time, and
that is where this page starts.

## What the region actually pays for

For one tracker tick of one region, vanilla walks every tracked entity in insertion order and, per
entity:

1. decides whether its viewers have to be told anything this tick: a forced resync, a pending sync, the
   entity's update interval, or dirty synched values;
2. builds the packets of the tick - a motion packet, a movement packet or an absolute position sync, the
   synched data packet, a head rotation;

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
    N plan(s) built off the region, N packet(s), N ns per plan on average, N ns moved off the region
```

`capture(s)` is how many entity ticks left the region, `applied` how many plans came back and were sent, and
the inline breakdown says why the rest stayed. `plan(s)` is how many plans the pool actually produced - a
capture that never came back is a capture, not a plan - and the average divides by that, so a failing pool
does not understate the cost. `packet(s)` counts what those plans carried, and the last two numbers are the
wall time the workers spent planning, which is the work the region no longer does.

The block appears when the compute engine is running, next to the container, loot, pathfinding and hopper
blocks.

## What to expect

- A healthy pool answers within one tick, so a capture that was accepted is almost always applied;
  `inline` is mostly `nothing to send` and `no viewers`.
- On a packed world the consumer's own queue is the governor, not an error: with the shipped policy
  `maxQueuedTasks` is 512 and four plans run at a time, so a region with hundreds of moving entities
  will see `rejected` grow and those ticks simply run inline. That is the designed ceiling, not a
  symptom; if `rejected` stays at zero the world is too small to matter.
- A slow pool coalesces movement: the plan of the tick that was lost and the state of the tick after it
  end up in one packet. The client reaches the same place, one packet later and with one fewer packet.
- There is no switch: the path is on, and the failure path is the vanilla block. Its limits are an
  ordinary consumer policy (`entity-tracking`: four plans at a time, 512 queued, a one-second wait as
  shipped), so a `consumers.entity-tracking` section in `config/tuff.yml` tunes them - a limit, not an
  enable.

## Gates

`TuffTrackingTestSuite` runs five gates, and they answer different questions:

- **the planner against a copy of vanilla's block.** `VanillaSendBlock` is a second transcription of
  `ServerEntity.sendChangesInline`, written in one flat method with `createMovePacket` inlined, and ten
  thousand seeded states must produce the same packets, in the same order, with the same state to adopt.
  Editing the planner alone now fails here. What it cannot prove is that the copy is vanilla - only that
  two independent readings of the same method agree - and the report says so;
- **the pipeline against the region's own path.** Fifty viewers and five hundred entities, twenty ticks,
  with movement, teleports, data changes and removals, comparing the per connection, per entity packet
  stream of the offloaded run with the inline one;
- **the update-interval phase over a thousand ticks.** Viewers join and leave all run long, plans are
  captured and dropped, and the entity's update counter has to advance exactly once per tick whatever the
  plan did. This is the gate of the drop path: a dropped plan that does not turn its tick into the
  region's own work shifts `updateInterval` and the forced position every sixty ticks forever;
- **the new viewer rule.** After a viewer starts tracking an entity, the first movement packet about it
  must be an absolute sync, never a relative delta, and the run must have dropped a plan for it;
- **the degraded pools.** One loses every plan and one never answers, both of which must leave every
  connection consistent and send the data inline.

The dirty capture has its own gate on the real `SynchedEntityData`: a dropped capture is captured again,
a value written between the capture and the clear survives, and an item stack is copied at capture time.

The numbers of the pipeline gate, on a two worker pool:

```
parity:  50 viewer(s), 500 entity(s), 20 tick(s), 358754 packet(s) per viewer side,
         3434 plan(s) applied off the region, 0 stale, 5881700 ns moved off the region
phase:   1000 tick(s), 835 plan(s), 809 applied, 24 stale (new viewer)
```

That is 358 754 packets on each side of the comparison and no difference in any of them, and about
1.7 µs of packet assembly per plan that the region no longer does - roughly 0.29 ms per tracker tick for
that world. The figure is the worker time of the plan, which is exactly the work that left the region;
the capture the region still pays is not subtracted from it. `stale` is zero because the gate waits for
each tick's plans before the next tick; the thousand-tick gate is where drops happen on purpose.

## What a viewer cannot tell

- The packets about one entity are the packets the region would have sent, in the same order, from the
  same planner; and the planner is held to a copy of vanilla's block. The tick they were sent in is the
  next one.
- A viewer that starts tracking an entity is never handed a relative delta: the plan of that tick is
  dropped and the region sends the absolute sync a new viewer needs.
- An entity that is removed, or whose plan misses its slot, loses the updates that were coalesced into
  the next one and then gets the removal, which is the last word about it.

## One ordering difference

Vanilla sends, for one tick: the passenger packet, then the entity's own packets. Here the plan of the
previous tick is sent at the very top of the tick, before the passenger packet of the current one, so a
connection sees `pos(N-1)`, `SetPassengers(N)`, `pos(N)`. The two are independent - a passenger attach
does not depend on the vehicle's position and the next plan corrects it anyway - but it is not vanilla's
interleaving, and it is the price of applying the plan before anything of the current tick can move the
state it was built against. The per entity packet stream is unaffected, which is what the gate compares.
