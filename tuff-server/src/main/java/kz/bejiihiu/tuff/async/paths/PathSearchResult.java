package kz.bejiihiu.tuff.async.paths;

import net.minecraft.world.level.pathfinder.Path;
import org.jspecify.annotations.Nullable;

/**
 * What one search produced.
 *
 * <p>A search returns "no path" often, and a compute task may not return {@code null}, so absence is
 * part of the value instead of being the value.
 *
 * @param path  the path, or {@code null} when the search found none
 * @param nanos time the search took on the worker
 */
record PathSearchResult(@Nullable Path path, long nanos) {
}
