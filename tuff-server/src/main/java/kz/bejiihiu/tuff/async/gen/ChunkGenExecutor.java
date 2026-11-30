package kz.bejiihiu.tuff.async.gen;

import ca.spottedleaf.concurrentutil.executor.PrioritisedExecutor;

/**
 * A prioritised executor that generation stages schedule on.
 *
 * <p>This is the type Moonrise stores in {@code ChunkTaskScheduler.parallelGenExecutor}. It is a
 * {@link PrioritisedExecutor} plus the two lifecycle methods the chunk scheduler itself calls
 * during a halt, which the base contract does not have: {@link #halt()} removes the executor's work
 * from the pool, and {@link #isActive()} is what the sixty second wait in
 * {@code ChunkTaskScheduler.halt} polls.
 *
 * <p>The interface exists so the scheduler can hold either the real Moonrise queue or the rental
 * adapter without knowing which one it got. Everything downstream - {@code AreaDependentQueue},
 * {@code ChunkUpgradeGenericStatusTask}, the halt sequence - keeps using the
 * {@link PrioritisedExecutor} contract.
 */
public interface ChunkGenExecutor extends PrioritisedExecutor {

    /**
     * Stops handing work to the backing pool.
     *
     * <p>Called once while the chunk system shuts down. Queued work is not thrown away: the adapter
     * keeps its fallback queue and whatever is still in flight counts as active until it returns.
     */
    void halt();

    /**
     * Reports whether this executor still owns work that has not finished.
     *
     * <p>The chunk scheduler's halt wait treats {@code false} as "the chunk system is idle". A
     * rented body that is still writing its {@code ProtoChunk} must therefore keep this
     * {@code true}, even though no work is queued in the Moonrise pool itself.
     *
     * @return {@code true} while a queued or running body may still touch chunk data
     */
    boolean isActive();
}
