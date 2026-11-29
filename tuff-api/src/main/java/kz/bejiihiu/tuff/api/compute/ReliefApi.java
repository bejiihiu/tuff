package kz.bejiihiu.tuff.api.compute;

import org.bukkit.Bukkit;

/**
 * Hands a pure computation from a region to the region relief path.
 *
 * <p>The relief path exists for one situation: a region thread is behind and has work it can do
 * without owning anything for a moment. The caller captures an immutable snapshot on its own thread,
 * this API computes a value from it on a pool worker, and the result comes back on the same region
 * thread, where it may touch the world.
 *
 * <pre>{@code
 * final ReliefApi relief = TuffCompute.relief().orElse(null);
 * if (relief == null) {
 *     rebuildNow();                                   // no relief path on this server
 *     return;
 * }
 * final ReliefRequest<Cells, Colours> request = ReliefRequest.<Cells, Colours>builder(this, block.getLocation())
 *     .label("map-colour")
 *     .waitBudget(Duration.ofMillis(50))
 *     .snapshot(() -> capture(block))
 *     .compute(cells -> ColourMap.rebuild(cells))
 *     .complete(outcome -> {
 *         if (outcome instanceof ReliefOutcome.Applied<Colours> applied) {
 *             block.setBlockData(applied.value(), false);
 *         }
 *     })
 *     .build();
 * if (relief.submit(request).execution() == ReliefExecution.REFUSED) {
 *     rebuildNow();                                   // nothing ran, the region owns the work again
 * }
 * }</pre>
 *
 * <p>Offloading is never required: every submission is allowed to run inline, and a caller that can
 * work without it should always be able to fall back. The API is additive next to
 * {@link TuffCompute#scheduler()}: relief work goes to its own consumer with its own queue bound,
 * its own in-flight cap per region and a core reserved for it, so a plugin's ordinary submissions
 * cannot starve it and it cannot starve them.
 *
 * <p>All methods are thread safe. The one rule about threads is that
 * {@link #submit(ReliefRequest)} must be called on the region thread that owns the request's
 * location, because that is where the snapshot is taken and where the result is applied.
 */
public interface ReliefApi {

    /**
     * Submits one request to the relief path of the region that owns its location.
     *
     * <p>Must be called on the thread that is currently ticking the region that owns
     * {@link ReliefRequest#world()} at {@link ReliefRequest#chunkX()}, {@link ReliefRequest#chunkZ()}
     * - the same thread {@link Bukkit#isOwnedByCurrentRegion(org.bukkit.World, int, int)} answers
     * {@code true} for. The snapshot is taken by this call, before anything is queued.
     *
     * <p>The call never blocks for a worker and never waits for the relief service. It returns one
     * of three verdicts through {@link ReliefHandle#execution()}:
     * {@link ReliefExecution#ASYNC} when the body is queued for a worker,
     * {@link ReliefExecution#INLINE} when it already ran on the calling thread, and
     * {@link ReliefExecution#REFUSED} when nothing was queued and nothing ran. Only the last one
     * leaves the work with the caller with no callback to follow.
     *
     * <p>Every request that is not refused ends in exactly one {@link ReliefOutcome} delivered to
     * {@link ReliefRequest#complete()} on the region thread, unless the region or the plugin
     * disappears first; then the callback is dropped rather than run off-region.
     *
     * @param request the request to run
     * @param <S>     type of the request's snapshot
     * @param <R>     type of the computed value
     * @return the handle of the request, never {@code null}
     * @throws NullPointerException  if {@code request} is {@code null}
     * @throws IllegalStateException if this API has been shut down, if the plugin of the request is
     *     not enabled, or if the caller is not the ticking thread of the region that owns the
     *     request's location
     */
    <S, R> ReliefHandle submit(ReliefRequest<S, R> request);

    /**
     * Reports whether this API stopped accepting submissions.
     *
     * <p>The server shuts the API down while it stops, before the compute engine goes away. After
     * that every {@link #submit(ReliefRequest)} fails with {@link IllegalStateException};
     * {@link TuffCompute#relief()} is empty as well. Requests that were already in flight are not
     * cancelled by the shutdown: they finish, or fail as dropped when the engine stops under them.
     *
     * @return {@code true} once the API refuses new submissions
     */
    boolean isShutdown();
}
