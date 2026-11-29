package kz.bejiihiu.tuff.api.compute;

import java.util.Objects;

/**
 * The terminal state of one relief request, delivered once to the request's completion callback.
 *
 * <p>Exactly one of the three cases happens for a request that ran: the value was produced and
 * applied ({@link Applied}), the request was refused by the region before applying anything
 * ({@link Rejected}), or the computation or the callback itself failed ({@link Failed}). A
 * {@linkplain ReliefExecution#REFUSED refusal} is the one outcome the callback never sees: nothing
 * ran, so there is nothing to report, and the caller learns about it from
 * {@link ReliefHandle#execution()} instead.
 *
 * <p>The callback that receives this value runs on the region thread that owns the location of the
 * request, so {@link Applied#value()} may be written into world state there. The one exception is a
 * region that cannot accept the delivery at all - it has stopped, the world is gone, or the server is
 * shutting down - in which case the callback is dropped rather than run on a foreign thread. A
 * callback must therefore never assume it is holding anything it can mutate unless it checks the
 * region itself; for the normal path it is the region thread and it may.
 *
 * @param <R> type of the computed value
 */
public sealed interface ReliefOutcome<R>
    permits ReliefOutcome.Applied, ReliefOutcome.Rejected, ReliefOutcome.Failed {

    /**
     * Returns where the body of this request ran, or that it did not run.
     *
     * <p>This is the final answer for the request, which is not always what
     * {@link ReliefHandle#execution()} said right after submission: a request that was handed to the
     * pool can still fall back to inline execution when it expires in the queue, and this value
     * reports where the body really ran.
     *
     * @return how the body was executed, never {@code null}
     */
    ReliefExecution execution();

    /**
     * Creates an {@link Applied} outcome.
     *
     * @param execution where the body ran
     * @param value     the computed value
     * @param <R>       type of the computed value
     * @return the outcome
     * @throws NullPointerException if the execution or the value is {@code null}
     */
    static <R> ReliefOutcome<R> applied(final ReliefExecution execution, final R value) {
        return new Applied<>(execution, value);
    }

    /**
     * Creates a {@link Rejected} outcome.
     *
     * @param execution where the body ran, or that it did not run
     * @param reason    why the result was dropped
     * @param <R>       type of the value the request would have produced
     * @return the outcome
     * @throws NullPointerException if the execution or the reason is {@code null}
     */
    static <R> ReliefOutcome<R> rejected(final ReliefExecution execution, final Reason reason) {
        return new Rejected<>(execution, reason);
    }

    /**
     * Creates a {@link Failed} outcome.
     *
     * @param execution where the body ran, or that it did not run
     * @param failure   what went wrong
     * @param <R>       type of the value the request would have produced
     * @return the outcome
     * @throws NullPointerException if the execution or the failure is {@code null}
     */
    static <R> ReliefOutcome<R> failed(final ReliefExecution execution, final Throwable failure) {
        return new Failed<>(execution, failure);
    }

    /**
     * A request whose computation produced a value and whose result was applied.
     *
     * <p>The region thread ran the callback with this value; the body itself ran wherever
     * {@link #execution()} says.
     *
     * @param execution where the body ran
     * @param value     the computed value, never {@code null}
     * @param <R>       type of the computed value
     */
    record Applied<R>(ReliefExecution execution, R value) implements ReliefOutcome<R> {

        /**
         * Validates the outcome.
         *
         * @param execution where the body ran
         * @param value     the computed value
         * @throws NullPointerException if the execution or the value is {@code null}
         */
        public Applied {
            Objects.requireNonNull(execution, "execution");
            Objects.requireNonNull(value, "value");
        }
    }

    /**
     * A request that reached the region but produced no applied value.
     *
     * <p>Nothing was written; the reason says why. A callback must not mutate world state for this
     * outcome: none of the reasons proves that the snapshot it computed from is still usable.
     *
     * @param execution where the body ran, or {@link ReliefExecution#REFUSED} when it never did
     * @param reason    why the result was dropped
     * @param <R>       type of the value the request would have produced
     */
    record Rejected<R>(ReliefExecution execution, Reason reason) implements ReliefOutcome<R> {

        /**
         * Validates the outcome.
         *
         * @param execution where the body ran
         * @param reason    why the result was dropped
         * @throws NullPointerException if the execution or the reason is {@code null}
         */
        public Rejected {
            Objects.requireNonNull(execution, "execution");
            Objects.requireNonNull(reason, "reason");
        }
    }

    /**
     * A request whose computation, or whose completion callback, threw.
     *
     * <p>A failing body is never rerun inline: it would almost certainly fail again and only cost
     * region time. The original throwable is delivered as it was thrown.
     *
     * @param execution where the body ran, or {@link ReliefExecution#REFUSED} when it never did
     * @param failure   what went wrong, never {@code null}
     * @param <R>       type of the value the request would have produced
     */
    record Failed<R>(ReliefExecution execution, Throwable failure) implements ReliefOutcome<R> {

        /**
         * Validates the outcome.
         *
         * @param execution where the body ran
         * @param failure   what went wrong
         * @throws NullPointerException if the execution or the failure is {@code null}
         */
        public Failed {
            Objects.requireNonNull(execution, "execution");
            Objects.requireNonNull(failure, "failure");
        }
    }

    /**
     * Why a request produced no applied value.
     */
    enum Reason {

        /**
         * The version the snapshot was taken from is no longer the current one.
         *
         * <p>Applying the result would write state computed from a world that has moved on. Only
         * reported when the request declared a
         * {@linkplain ReliefRequest.Builder#snapshotVersion(java.util.function.LongSupplier) snapshot
         * version}; a request without one is never stale.
         */
        STALE,

        /**
         * The result became available after the request's wait budget had run out.
         *
         * <p>The caller asked not to be bothered after that point, so the computed value is dropped
         * instead of applied. Work that ran inline is never expired: the region already paid for it.
         */
        EXPIRED,

        /**
         * The caller cancelled the request.
         *
         * <p>Cancellation is cooperative: the body is not interrupted and is not removed from the
         * pool, it simply is not applied.
         */
        CANCELLED,

        /**
         * The result could not be delivered: the region stopped, the world went away, or the engine
         * dropped the request on shutdown.
         */
        DROPPED
    }
}
