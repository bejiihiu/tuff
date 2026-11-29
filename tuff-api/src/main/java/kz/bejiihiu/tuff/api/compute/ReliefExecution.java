package kz.bejiihiu.tuff.api.compute;

/**
 * What the relief path did with the body of one submission.
 *
 * <p>The value answers one question: where did the computation itself run, or did it run at all.
 * It says nothing about whether the result was applied - that is what {@link ReliefOutcome} is for.
 *
 * <p>Offloading is always on and always optional: every value here is a correct outcome, and a
 * caller must handle all three. A region that is behind offloads; a region that cannot offload runs
 * the body itself; a caller that does not need the result right now can be refused without any work
 * happening at all.
 */
public enum ReliefExecution {

    /**
     * The body ran on a compute pool worker, off the region thread.
     *
     * <p>This is the only value that means the region thread was relieved of the work.
     */
    ASYNC,

    /**
     * The body ran on the region thread that submitted it.
     *
     * <p>The relief path fell back to inline execution - the queue was full, the per-region in-flight
     * cap was reached, the engine was shutting down, or the queued request expired before a worker
     * picked it up. The result is still delivered the same way and on the same thread, so the caller
     * does not need a separate code path; it only learns that this request did not save the region
     * any time.
     */
    INLINE,

    /**
     * The body did not run and will not run.
     *
     * <p>Either the request was refused before anything was queued, or it ended without ever
     * reaching the body. Nothing was applied and no completion callback runs for a refusal: the
     * caller still owns the work and has to do it itself. The requests that reach this value are the
     * ones whose wait budget was already exhausted, and the ones whose region stopped before the
     * body started.
     */
    REFUSED
}
