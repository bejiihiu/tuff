/**
 * The redstone path on region threading: the physics event that is no longer built for nobody, the reads a
 * cascade is allowed to remember, and the counters of the neighbour updates a region could not deliver.
 *
 * <p>Signal propagation is not a compute task and never becomes one: a wire update is an ordered sequence of
 * world mutations made on the region thread, and a plugin can see and veto each one through
 * {@code BlockRedstoneEvent}. This package therefore adds observability and two local shortcuts, not offload:
 *
 * <ul>
 *   <li>{@link kz.bejiihiu.tuff.async.redstone.RedstoneRegionState} owns the per-region read memo of one
 *       neighbour cascade and the once-per-region drop log;</li>
 *   <li>{@link kz.bejiihiu.tuff.async.redstone.RedstoneCascadeMemo} is the memo itself;</li>
 *   <li>{@link kz.bejiihiu.tuff.async.redstone.RedstoneMetrics} counts cascades, refusals and saved work, and
 *       renders the line {@code /tuff compute} prints.</li>
 * </ul>
 *
 * <p>Neighbour-update coalescing, a power batch and a topology cache are all absent on purpose. Each one
 * changes behaviour that plugins observe: the number of {@code BlockPhysicsEvent}s, the power a plugin
 * rewrites through {@code BlockRedstoneEvent}, or the cost of proving that a cached connection mask is still
 * valid. The read memo and the event guard above buy their share without touching any of that.
 */
@NullMarked
package kz.bejiihiu.tuff.async.redstone;

import org.jspecify.annotations.NullMarked;
