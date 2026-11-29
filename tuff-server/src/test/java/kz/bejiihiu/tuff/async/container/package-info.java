/**
 * Tests for the offloaded container slot diff.
 *
 * <p>Two classes, two questions. {@link kz.bejiihiu.tuff.async.container.ContainerSlotDiffParityTest}
 * answers "does the offloaded path send exactly the bytes the synchronous path sends", over ten
 * thousand seeded cases. {@link kz.bejiihiu.tuff.async.container.ContainerSlotSyncWiringTest} answers
 * "is the path actually wired, does the engine see the consumer, and does the operator see the
 * numbers".
 *
 * <p>Both run with every feature flag and a real vanilla registry set, because the packets are encoded
 * with the production codec and the stacks carry real components.
 */
@NullMarked
package kz.bejiihiu.tuff.async.container;

import org.jspecify.annotations.NullMarked;
