/**
 * The plugin-facing relief API and the server side that makes it real.
 *
 * <p>{@link kz.bejiihiu.tuff.compute.relief.api.RegionReliefApi} turns one
 * {@link kz.bejiihiu.tuff.api.compute.ReliefRequest} into one submission on the {@code region-relief}
 * consumer: it resolves the region that owns the request's location, refuses the call when the region
 * cannot take it, and hands everything else to
 * {@link kz.bejiihiu.tuff.api.compute.ReliefSubmission}. There is no second queue, no second budget
 * and no second worker: the engine's relief path is the only consumer involved.
 *
 * <p>{@link kz.bejiihiu.tuff.compute.relief.api.ReliefApiBootstrap} is the wiring: the compute
 * bootstrap installs the API when the engine starts and shuts it down before the engine stops.
 */
@NullMarked
package kz.bejiihiu.tuff.compute.relief.api;

import org.jspecify.annotations.NullMarked;
