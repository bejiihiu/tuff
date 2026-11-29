/**
 * Assembly and lifecycle of the unified thread layer.
 *
 * <p>This package is the only place that knows every component at once. It builds the pool registry,
 * the thread registry, the factory, the topology probe, the resource controller, the probe registry and
 * the metrics view in one order, then exposes them through {@link kz.bejiihiu.tuff.threads.UnifiedThreadManager}
 * and drives start and shutdown through {@link kz.bejiihiu.tuff.threads.internal.spi.ThreadManagerRuntime}.
 *
 * <p>Two rules shape everything here. First, construction is side effect free: no pool is registered and
 * no thread is created until {@code start()}. Second, shutdown is bounded and one directional: pools stop
 * accepting specs, then the factory stops creating, then the registry stops accounting, then probes, then
 * the sampler and finally admission. Nothing blocks, joins or waits in that path, because it runs inside
 * the window where a slow shutdown looks exactly like a hung server.
 *
 * <p>Default pools are registered at the depth the layer can deliver, not at a depth a key asks for.
 * Region execution, chunk generation, chunk IO and network start at L2 because the runtime always wraps
 * their threads; the compute placeholders stay at L1 until the compute adapter registers them at L4;
 * chat, the background executor and short lived services stay at L1 because Paper owns them and exposes
 * no hook to hand them over. Registration never moves a pool's queue or steals its work.
 */
@NullMarked
package kz.bejiihiu.tuff.threads.internal.runtime;

import org.jspecify.annotations.NullMarked;
