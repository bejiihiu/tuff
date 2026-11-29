/**
 * Tests for the offloaded loot unpack.
 *
 * <p>Two classes, two questions. {@link kz.bejiihiu.tuff.async.loot.LootUnpackParityTest} answers
 * "does the offloaded unpack write exactly the container vanilla's fill writes", over ten thousand
 * seeded cases, and measures what the two ways to open a container cost the region.
 * {@link kz.bejiihiu.tuff.async.loot.LootUnpackRaceTest} answers "does exactly one roll reach the
 * container when two things happen at once, and does the operator see why the path fell back".
 *
 * <p>Both run against the loaded vanilla data pack with every feature flag, so the tables, the
 * registries and the components are the real ones.
 */
@NullMarked
package kz.bejiihiu.tuff.async.loot;

import org.jspecify.annotations.NullMarked;
