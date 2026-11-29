/**
 * The open container sync path: slot comparison and packet assembly on the compute pool.
 *
 * <p>{@code AbstractContainerMenu.broadcastChanges} compares every slot of every open menu against what
 * the client is believed to hold, every tick, and builds a packet for each difference. The comparison
 * walks item identity, count and every component; building the packet copies the stack and encodes it.
 * None of that needs the region thread to be the one that does it.
 *
 * <p>This package splits the path in two. On the region: the capture ({@link
 * kz.bejiihiu.tuff.async.container.ContainerSlotDiff.SlotSnapshot}), the state bookkeeping, and the
 * apply - packets are sent through the menu's own synchronizer, in the original slot order, so state ids
 * and packet order are exactly what the client already sees. On a compute worker: {@link
 * kz.bejiihiu.tuff.async.container.ContainerSlotDiff#compare} and {@link
 * kz.bejiihiu.tuff.async.container.ContainerSetSlotEncoder}.
 *
 * <p>Nothing here is a mode. The path runs whenever a menu is broadcast, and the synchronous loop of
 * the menu itself is the fallback for every case where the result cannot be used: no engine, no
 * registry access, a refused submission, a menu that moved on. That fallback is the same code vanilla
 * runs, which is what makes the parity gate in the tests meaningful.
 */
@NullMarked
package kz.bejiihiu.tuff.async.container;

import org.jspecify.annotations.NullMarked;
