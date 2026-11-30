/**
 * Tests of the per player info bars.
 *
 * <p>{@code tuff-server}'s test task only runs suite classes, so {@link kz.bejiihiu.tuff.bars.BarsTestSuite}
 * is what pulls these in. The suite pins the pure halves - state, store, thresholds, formatting - and the
 * two structural claims that are easy to break silently: every read happens inside the player's own task,
 * and no file in the package creates a thread or schedules on a region scheduler.
 */
@NullMarked
package kz.bejiihiu.tuff.bars;

import org.jspecify.annotations.NullMarked;
