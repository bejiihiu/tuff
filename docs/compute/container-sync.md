# Container slot sync

An open menu compares every slot against what the client is believed to hold, every tick, and builds a
packet for each difference. Tuff does the comparison and the packet assembly on a compute worker and keeps
only the capture, the bookkeeping and the send on the region. There is nothing to enable.

## What the tick does

`AbstractContainerMenu.broadcastChanges` is the vanilla loop: for every slot it fires the slot listeners,
compares the slot with the client's copy, and when they differ it forces the copy and sends
`ClientboundContainerSetSlotPacket`. The comparison walks the item, the count and every data component, and
it runs for every slot of every open menu on every tick - a double chest is 54 comparisons per player per
tick, and a menu with a custom 54 slot inventory is the same again.

The capture and the comparison are now split:

| On the region tick | On a compute worker |
| --- | --- |
| `begin`: decide whether this tick can be offloaded, take the previous result | - |
| per slot: `triggerSlotListeners` (unchanged), then `record`: copy the slot and the client's projection | - |
| `end`: apply the previous result - force the client copies and send, in slot order | - |
| - | `compare`: `ItemStack.matches` per captured slot, keep the ones that differ |
| - | `encode`: build each `ClientboundContainerSetSlotPacket` with its predicted state id and serialise it |
| `end`: submit this tick's capture under the `container-sync` consumer | - |

Because the region applies the result at the *next* broadcast, a slot change reaches the client one tick
later than vanilla would send it. Everything else is unchanged: the send goes through the menu's own
synchronizer, so the client sees ordinary container set slot packets in slot order.

## When it does not apply the result

An offload is only worth anything if the failure path is free. The region runs vanilla's loop for the tick
- same stacks, same order, same synchronizer - whenever the computed result cannot be used:

- the engine is not running, no registry access is available yet, or the pool refused the submission;
- remote updates are suppressed for this tick;
- the result belongs to another tick, another thread, another synchronizer, another state id or another
  slot count;
- the client told the server about new slots since the capture;
- a slot the result was about to send moved again in the meantime.

Slots that moved but are *not* part of the result do not invalidate it: they are captured this tick and
sent with the next result, exactly like a change that arrived while the worker was busy.

## Cost and gain

On the region, a tick now pays a copy per possibly-changing slot plus the listener comparison the menu
already did, and it saves the component comparison and the packet construction. Empty slots are skipped
entirely on both sides. The encoded payload is produced on the worker; the connection re-encodes it on the
netty thread as it does for every packet, so the payload is duplicated work rather than a saving. It is
computed anyway because it is what the byte level parity gate compares and what the `bytes` counter
reports.

## Configuration

None. The consumer id is `container-sync`, the priority is `NORMAL`, the task type is `CUSTOM`, at most half
of the execution capacity runs container tasks concurrently, and the queue is bounded at 1024 captures with
`REJECT` overflow - a refused capture is an inline tick, never a lost update.

`config/tuff.yml` can carry a `consumers.container-sync` section like any other consumer: it is a limit,
not a switch.

## Observability

`/tuff compute consumers` prints the block below the consumer table:

```
  container slot diff: N capture(s), N applied, N warm-up(s), N inline fallback(s), N stale, N rejected, N failed
    N slot packet(s), N byte(s) assembled off the region
```

`captures` counts the ticks handed to the pool, `applied` the results the region could use, `warm-up(s)`
the broadcasts that had nothing to apply because the menu had not handed a capture to the pool yet (the
first broadcast of every open menu), `inline fallback(s)` the ticks that ran vanilla's loop although the
menu had already captured, `stale` the results that arrived too late or were invalidated, `rejected` the
submissions the pool refused, `failed` the captures the pool could not compute, and `packet(s)`/`byte(s)`
what the offloaded path assembled outside the region. A stale result also counts as an inline fallback:
the tick paid the region path.

The two are separate counters on purpose. On a healthy server `warm-up(s)` sits at roughly one per open
menu and `inline fallback(s)` stays near zero; a server where `inline fallback(s)` grows together with
`captures` has no working engine or no share in the pool, and that is a failure of the offload, not a
different mode.

## Parity

The gate is a differential test over ten thousand seeded container states - single and double chests, a 54
slot custom menu, a shulker, a single slot menu, each empty, full and partly filled - plus the two cases
that are easy to get wrong: a slot that moves while the capture is in flight, and a slot the client already
reports as a hash. Both sides are encoded with the production codec and compared byte for byte, state ids
included; any extra or missing packet fails the case. The harness lives in `tuff-parity`.
