/**
 * Gates of the redstone path: the physics event guard, the cascade memo, the ownership counters and the wire
 * shape rule.
 *
 * <p>Nothing here needs a world or a region. The shape and parity gates drive the real wire block over a
 * {@code HashMap} that answers the eight methods of a {@code BlockGetter}; the guard gate counts constructed
 * events; the counter gate drives the real neighbour-updater branches with the region test forced. The
 * tick-exact signal gate - repeater chains, torch clocks and piston doors on a live server - cannot run in a
 * plain JUnit thread, because the wire reads the region data directly and a test thread has none.
 */
@NullMarked
package kz.bejiihiu.tuff.async.redstone;

import org.jspecify.annotations.NullMarked;
