/**
 * The colour picker of a map band, kept out of the multiset that vanilla allocated per pixel.
 *
 * <p>{@code MapItem.update} samples a handful of blocks for every pixel of one sixteenth of the map and
 * needs the colour that most of those samples agree on. Vanilla counted them in a
 * {@code LinkedHashMultiset} and copied that multiset sorted by count, per pixel, which is ten or more
 * objects for work that is two array writes. {@link kz.bejiihiu.tuff.maps.MapColorTally} does the same
 * job in two arrays and returns the colour vanilla returned, ties included.
 *
 * <p>This is not an offload and has no configuration: it is the same loop, on the same thread, at the
 * same point of the tick.
 */
@NullMarked
package kz.bejiihiu.tuff.maps;

import org.jspecify.annotations.NullMarked;
