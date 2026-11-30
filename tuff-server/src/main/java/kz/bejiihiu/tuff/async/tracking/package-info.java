/**
 * Entity tracking, computed off the region and sent from it.
 *
 * <p>Vanilla's tracker tick visits every tracked entity, decides whether its viewers have to be told
 * anything, and builds the packets of this tick - position, motion, synched data, head rotation - right
 * there on the region thread. The decision and the packet assembly are pure arithmetic over values the
 * region can copy out; only the send has to stay, because the wire order of a connection is the order
 * the region calls {@code send}.
 *
 * <p>So this package splits one tracker tick into three steps:
 *
 * <ol>
 *     <li>the region copies the entity's state into a {@link kz.bejiihiu.tuff.async.tracking.TrackingInput}
 *     and hands it to the compute pool;</li>
 *     <li>a worker turns it into a {@link kz.bejiihiu.tuff.async.tracking.TrackingUpdate} - the packets
 *     of the tick in vanilla's wire order (motion, position, synched data, head rotation), and the state
 *     that becomes true once they are sent;</li>
 *     <li>the region applies the plan in the same tracker slot on the next tick, sends the packets
 *     through the same synchronizer and only then adopts the state.</li>
 * </ol>
 *
 * <p>What stays on the region and always will: visibility, spawn and removal, passengers, item frames
 * and their maps, new minecarts, attribute sync, velocity sync, and every plugin-visible hook those
 * touch. What moves: the movement decision, the relative delta encoding, the position path, and the
 * synched data packet. Nothing here is configured and nothing can be switched off; every refusal is an
 * inline tick, which is the vanilla code path.
 */
@NullMarked
package kz.bejiihiu.tuff.async.tracking;

import org.jspecify.annotations.NullMarked;
