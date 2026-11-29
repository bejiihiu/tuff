package kz.bejiihiu.tuff.api.compute;

/**
 * The handle of one relief request, returned by {@link ReliefApi#submit(ReliefRequest)}.
 *
 * <p>It carries the verdict of the submission moment ({@link #execution()}) and the cooperative
 * cancellation flag. The result itself is not kept here: it is delivered to the request's completion
 * callback on the region thread, at most once.
 *
 * <p>All methods are thread safe and cheap; none of them blocks, joins or waits for the request.
 */
public interface ReliefHandle {

    /**
     * Returns how the submission was handled when {@link ReliefApi#submit(ReliefRequest)} returned.
     *
     * <p>{@link ReliefExecution#ASYNC} means the request was accepted and the body is queued for a
     * pool worker. {@link ReliefExecution#INLINE} means the body already ran on the calling region
     * thread and the completion callback already ran too. {@link ReliefExecution#REFUSED} means
     * nothing was queued and nothing ran: no callback follows, the caller owns the work.
     *
     * <p>This is a snapshot of the submission moment, not a promise. An {@code ASYNC} request whose
     * queued slot expires falls back to inline execution, and the completion callback sees that in
     * {@link ReliefOutcome#execution()}. The value never moves back towards
     * {@link ReliefExecution#ASYNC}.
     *
     * @return the submission verdict, never {@code null}
     */
    ReliefExecution execution();

    /**
     * Returns the label of the request, normalized to at most 64 characters.
     *
     * @return the label, never {@code null} and empty when the request had none
     */
    String label();

    /**
     * Requests cooperative cancellation and returns whether this call cancelled the request.
     *
     * <p>The body is never interrupted and never removed from the pool: a queued request still runs
     * and its value is discarded. What cancellation guarantees is that the value is not applied and
     * that the completion callback reports {@link ReliefOutcome.Reason#CANCELLED}.
     *
     * <p>When this method is called on the region thread that submitted the request, the completion
     * callback runs before this method returns. When it is called from another thread, the callback
     * runs later on the region thread, when the relief path reaches the request; it is never invoked
     * on the calling thread.
     *
     * @return {@code true} if this call moved the request to cancelled, {@code false} if it was
     *     already cancelled or had already reached its terminal state
     */
    boolean cancel();

    /**
     * Reports whether cancellation was requested.
     *
     * <p>This is the raw flag, not a terminal state: it is set even by a {@link #cancel()} call that
     * lost the race against a request that was finishing at that moment. {@link #isDone()} and the
     * outcome tell the two cases apart.
     *
     * @return {@code true} once a cancellation was requested
     */
    boolean isCancelled();

    /**
     * Reports whether the request reached its terminal state.
     *
     * <p>Terminal means no further callback will run for this request. A refused request is
     * terminal from the moment {@link ReliefApi#submit(ReliefRequest)} returns, because nothing runs
     * and no callback follows.
     *
     * @return {@code true} when the request can no longer change
     */
    boolean isDone();
}
