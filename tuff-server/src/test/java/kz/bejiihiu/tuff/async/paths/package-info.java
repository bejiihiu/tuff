/**
 * The gates of the offloaded path search: the section snapshot, the pure search, the wiring and the
 * pipeline.
 *
 * <p>Every gate runs against a grid of sections the test writes by hand, because a region thread does
 * not exist in a test and the whole point of the feature is what can be computed without one.
 */
@NullMarked
package kz.bejiihiu.tuff.async.paths;

import org.jspecify.annotations.NullMarked;
