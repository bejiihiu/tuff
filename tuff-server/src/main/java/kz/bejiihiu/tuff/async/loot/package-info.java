/**
 * The loot unpack of a container, rolled on the compute pool, applied on the region.
 *
 * <p>The first open of a loot container rolls its loot table and writes the result into the
 * container, on the region thread, inside the tick that handled the interaction. The roll is the
 * expensive half: item construction, pool traversal and functions such as
 * {@code minecraft:enchant_randomly} that walk a whole registry. This package takes the roll off the
 * region under the {@code loot-unpack} consumer at {@link kz.bejiihiu.tuff.compute.ComputePriority#LOW},
 * and leaves the region with the cheap half: verifying that the world did not move, clearing the
 * table, firing the event and writing the stacks into the slots.
 *
 * <p>Nothing here is configured and nothing can be switched off. When the pool is not running,
 * refuses the work, or a reader asks for the contents before the roll came back, the region runs the
 * vanilla path for that access: that is the failure path of an offload, not a mode.
 *
 * <p>Only the containers a datapack cannot make world dependent are offloaded. A loot table that
 * reads the world or an entity ({@code exploration_map}, {@code location_check}, entity targets and
 * the like) is refused and unpacked inline; {@code /tuff compute consumers} shows how many.
 */
@NullMarked
package kz.bejiihiu.tuff.async.loot;

import org.jspecify.annotations.NullMarked;
