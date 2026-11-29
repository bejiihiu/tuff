package kz.bejiihiu.tuff.async.tracking;

import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * Where a capture is handed over.
 *
 * <p>Two answers are meaningful and they are not the same: {@code null} means "there is nowhere to
 * send this" (no engine, engine not running, consumer not registered) and a thrown exception means "the
 * pool refused this particular work" (queue full, consumer limit, shutting down). Both leave the tick
 * on the region, and both are counted separately, because a permanently missing engine is a different
 * operational problem from a pool that is occasionally full.
 *
 * <p>The future completes with the plan, or exceptionally when the task failed.
 */
@FunctionalInterface
public interface TrackingPool {

    /**
     * Hands one capture to the pool.
     *
     * @param input capture of one tracked entity
     * @return the future of the plan, or {@code null} when no pool can take it
     */
    @Nullable CompletableFuture<TrackingUpdate> submit(TrackingInput input);
}
