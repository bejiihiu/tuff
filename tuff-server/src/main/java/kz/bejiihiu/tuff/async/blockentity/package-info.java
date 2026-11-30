/**
 * The hopper park, the hopper clusters, and the rule that keeps a hopper inside its own region.
 *
 * <p>Paper already skips <em>part</em> of a hopper tick when the hopper is empty or full. This package
 * skips the rest of it: a hopper that provably has nothing to do - every slot is a full stack and the
 * container in front of it is full, or the hopper and the container above it are both empty - does not
 * run its tick body at all. The decision is made on the region, in the tick body, and it never leaves
 * the region.
 *
 * <p>The cluster half is different, and it is a compute task. A relief window lets the region collect
 * the hoppers of a provably calm rectangle and hand their timeline to the {@code block-entities}
 * consumer of the compute engine; the region then applies the plan and skips the member ticks. Nothing
 * is submitted outside a relief window, and a refusal - no engine, a plugin listener, a border, a
 * changed slot - puts the hopper back on the vanilla path for that tick.
 *
 * <p>A parked hopper has to know when the world moved around it, so the region records the positions
 * whose contents changed ({@code Level.blockEntityChanged}) and the positions whose block changed
 * ({@code LevelChunk.setBlockState}) for the length of one tick, and a parked hopper looks at the
 * three positions it depends on: its own, its destination and its source. Nothing is polled, nothing
 * sleeps, and nothing is carried from one tick to the next.
 *
 * <p>The second rule is the one that makes the first one safe: a hopper may only read and write the
 * containers of its own region. Folia guards block writes per position, but a container is an object,
 * and {@code Level.getBlockEntity} only checks the class of the thread - so a hopper at a region border
 * could take a chest of the neighbouring region and mutate its slots from the wrong thread, without
 * even telling that region's comparator. Such a read is refused and counted, and the hopper stays on
 * the vanilla path.
 */
@NullMarked
package kz.bejiihiu.tuff.async.blockentity;

import org.jspecify.annotations.NullMarked;
