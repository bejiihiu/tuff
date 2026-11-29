/**
 * Pathfinding off the region: a section snapshot, a search on the compute pool, an application on the
 * region.
 *
 * <p>The vanilla search reads the live world and the live mob, so it can only run on the thread that
 * owns them. This package copies the sections a search may read, captures the handful of mob values
 * an evaluator asks for, runs the unchanged A* on a compute worker against both, and applies the
 * result on the region once the mob ticks again. Everything that mutates the world - following the
 * path, collisions while moving, sticking and timeouts - stays where it was.
 */
@NullMarked
package kz.bejiihiu.tuff.async.paths;

import org.jspecify.annotations.NullMarked;
