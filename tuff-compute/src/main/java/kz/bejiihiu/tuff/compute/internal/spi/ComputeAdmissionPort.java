package kz.bejiihiu.tuff.compute.internal.spi;

/**
 * Asks the platform whether one more task may start right now.
 *
 * <p>The engine already owns a per pool concurrency limit and the queue, so this port is not a second
 * scheduler: it is the one place where an outside authority - the shared permit ledger of the unified
 * thread layer - can refuse a start. The server installs a port backed by the resource controller, so
 * {@code thread-management.resources.max-concurrent-tasks} stops being a number nobody reads: every
 * claimed task, platform or virtual, must hold one unit of it while it runs.
 *
 * <p>The contract is a plain counter, not a handle: permits are fungible, the caller acquires one
 * before a task starts and releases exactly one when that task reaches a terminal state. Every claim
 * the dispatcher hands out must be matched by exactly one {@link #release()}, which is the same
 * discipline the consumer quota already follows.
 *
 * <p>{@link #tryAcquire()} must never block. A refused start leaves the task queued on purpose: a
 * capped pool has to keep its work in the queue, where the existing expiry and overflow rules apply,
 * instead of parking a worker on a permit.
 *
 * <p>{@link #unlimited()} is the default and the honest answer for an embedder without a thread
 * layer: there is no authority to ask, and the engine's own gate is the only limit. It is not a
 * disabled feature, it is "nobody outside this engine owns the permits".
 */
public interface ComputeAdmissionPort {

    /**
     * Tries to take one permit without waiting.
     *
     * @return {@code true} when a task may start, {@code false} when the platform is at its cap
     */
    boolean tryAcquire();

    /**
     * Returns one permit taken by {@link #tryAcquire()}.
     *
     * <p>Called exactly once per started task, on whichever thread reaches the task's terminal state.
     * Releasing more often than acquiring is a bug in the caller; an implementation may not corrupt
     * its own accounting when it happens.
     */
    void release();

    /**
     * Returns the port used when no platform authority is installed.
     *
     * @return a port that always allows a start and ignores releases
     */
    static ComputeAdmissionPort unlimited() {
        return UnlimitedAdmissionPort.INSTANCE;
    }
}
