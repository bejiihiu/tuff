package kz.bejiihiu.tuff.api.compute;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import kz.bejiihiu.tuff.compute.RegionRelief;
import kz.bejiihiu.tuff.compute.RegionReliefOwner;
import kz.bejiihiu.tuff.compute.RegionReliefWork;
import org.jspecify.annotations.Nullable;

/**
 * One {@link ReliefRequest} in flight on the region relief path.
 *
 * <p><b>Not part of the plugin contract.</b> The server constructs one submission per request, on
 * the region thread, after it has resolved which region owns the location; plugins submit through
 * {@link ReliefApi#submit(ReliefRequest)} and only ever see the {@link ReliefHandle}.
 *
 * <p>The class is the join point between the plugin-facing promise and the engine contract: it is
 * the {@link RegionReliefWork} the relief service runs, and it builds the {@link ReliefHandle} the
 * plugin holds. That handle is a thin view on purpose: the work itself is not part of the plugin
 * contract, so the object a plugin receives cannot be cast back to it.
 *
 * <ul>
 *   <li>the wait budget - a result that arrives after the caller's budget is dropped instead of
 *   applied;</li>
 *   <li>the snapshot version - a result computed from a snapshot whose version moved on is dropped
 *   as stale;</li>
 *   <li>cooperative cancellation - a cancelled request still runs, but its value is never applied
 *   and the outcome is reported exactly once.</li>
 * </ul>
 *
 * <p>Every terminal decision is taken behind one compare-and-set, so a request that is cancelled
 * while it completes still reports one outcome. The completion callback itself runs on the region
 * thread: when the relief service reports a terminal state from another thread - its one documented
 * exception, an owner port that refused the delivery - this class drops the notification and logs it
 * instead of running plugin code off-region.
 *
 * @param <S> type of the snapshot
 * @param <R> type of the computed value
 */
public final class ReliefSubmission<S, R> implements RegionReliefWork<S, R> {

    private static final System.Logger LOGGER = System.getLogger("TuffCompute");

    private final ReliefRequest<S, R> request;
    private final RegionReliefOwner owner;
    private final Thread ownerThread;
    private final @Nullable S snapshot;
    private final long startedAtNanos;
    private final long budgetNanos;
    private final @Nullable LongSupplier versionSource;
    private final long version;

    private final AtomicBoolean terminated = new AtomicBoolean();
    private final AtomicBoolean cancelled = new AtomicBoolean();

    private volatile ReliefExecution execution = ReliefExecution.REFUSED;
    private volatile boolean bodyStarted;
    private volatile boolean bodyOnOwnerThread;

    private ReliefSubmission(
        final RegionReliefOwner owner,
        final ReliefRequest<S, R> request,
        final @Nullable S snapshot
    ) {
        this.owner = owner;
        this.request = request;
        this.ownerThread = owner.thread();
        this.snapshot = snapshot;
        this.startedAtNanos = System.nanoTime();
        final @Nullable Duration budget = request.waitBudget();
        this.budgetNanos = budget == null ? Long.MAX_VALUE : nanos(budget);
        this.versionSource = request.snapshotVersion();
        this.version = this.versionSource == null ? 0L : this.versionSource.getAsLong();
    }

    /**
     * Captures the snapshot and hands the request to the relief path.
     *
     * <p>Called on the region thread that owns the request's location. The snapshot is taken before
     * the submission, so a supplier that throws costs a failed call instead of a leaked in-flight
     * slot, and the body never re-reads it. A request that is refused outright - a zero wait budget -
     * never reaches the snapshot at all: there is nothing to compute for a caller that needs the
     * value now.
     *
     * @param relief  the running relief service
     * @param owner   the region that owns the request's location
     * @param request the request to run
     * @param <S>     type of the snapshot
     * @param <R>     type of the computed value
     * @return the handle of the request, never {@code null}
     * @throws NullPointerException  if an argument or the snapshot is {@code null}
     * @throws IllegalStateException if called from a thread that is not the owner thread
     */
    public static <S, R> ReliefHandle start(
        final RegionRelief relief,
        final RegionReliefOwner owner,
        final ReliefRequest<S, R> request
    ) {
        Objects.requireNonNull(relief, "relief");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(request, "request");
        if (Thread.currentThread() != owner.thread()) {
            // the snapshot and the result both belong to the owner thread; there is nothing sensible to
            // do from anywhere else, so this fails before a snapshot is taken
            throw new IllegalStateException(
                "relief requests must be started from the region thread " + owner.thread().getName()
                    + ", not from " + Thread.currentThread().getName()
            );
        }
        if (exhausted(request)) {
            // "not worth waiting for" is a refusal, not an inline run: the caller said it needs the
            // value now, so it does the work itself instead of paying for it on the region thread
            final ReliefSubmission<S, R> refused = new ReliefSubmission<>(owner, request, null);
            refused.terminated.set(true);
            return refused.handle();
        }
        final S captured = Objects.requireNonNull(request.snapshot().get(), "snapshot");
        return new ReliefSubmission<>(owner, request, captured).dispatch(relief);
    }

    private ReliefHandle dispatch(final RegionRelief relief) {
        this.execution = ReliefExecution.ASYNC;
        try {
            relief.submit(this.owner, this);
        } catch (final RuntimeException | Error refusal) {
            // nothing reached the queue, so no terminal call is coming
            this.terminated.set(true);
            this.execution = ReliefExecution.REFUSED;
            throw refusal;
        }
        return this.handle();
    }

    private ReliefHandle handle() {
        return new Handle();
    }

    /**
     * Returns how the submission was handled at the moment it was handed to the relief path.
     *
     * @return the submission verdict, never {@code null}
     */
    private ReliefExecution execution() {
        return this.execution;
    }

    /**
     * Requests cooperative cancellation.
     *
     * @return whether this call cancelled the request
     */
    private boolean cancel() {
        if (!this.cancelled.compareAndSet(false, true)) {
            return false;
        }
        if (this.terminated.get()) {
            return false;
        }
        if (Thread.currentThread() == this.ownerThread) {
            // the caller is already where the callback belongs, so the cancellation can be reported
            // now instead of waiting for the request to reach the relief service's terminal path
            this.finish(ReliefOutcome.rejected(this.ranOn(), ReliefOutcome.Reason.CANCELLED));
        }
        return true;
    }

    @Override
    public S snapshot() {
        return Objects.requireNonNull(this.snapshot, "snapshot");
    }

    @Override
    public long epoch() {
        // the owner only knows whether the region still exists; the snapshot version is this
        // submission's own business and is checked in apply(), where the request is in hand
        return 0L;
    }

    @Override
    public R compute(final S value) throws Exception {
        if (!this.bodyStarted) {
            this.bodyOnOwnerThread = Thread.currentThread() == this.ownerThread;
            this.bodyStarted = true;
        }
        return this.request.compute().compute(value);
    }

    @Override
    public void apply(final R result) {
        if (!this.onOwnerThread()) {
            this.dropOffRegion("the result");
            return;
        }
        final ReliefExecution ran = this.ranOn();
        if (this.cancelled.get()) {
            this.finish(ReliefOutcome.rejected(ran, ReliefOutcome.Reason.CANCELLED));
            return;
        }
        if (ran == ReliefExecution.ASYNC && this.expired()) {
            this.finish(ReliefOutcome.rejected(ran, ReliefOutcome.Reason.EXPIRED));
            return;
        }
        if (this.versionSource != null && this.versionSource.getAsLong() != this.version) {
            this.finish(ReliefOutcome.rejected(ran, ReliefOutcome.Reason.STALE));
            return;
        }
        this.finish(ReliefOutcome.applied(ran, result));
    }

    @Override
    public void onFailure(final Throwable failure) {
        if (!this.onOwnerThread()) {
            this.dropOffRegion("the failure");
            return;
        }
        this.finish(this.cancelled.get()
            ? ReliefOutcome.rejected(this.ranOn(), ReliefOutcome.Reason.CANCELLED)
            : ReliefOutcome.failed(this.ranOn(), failure));
    }

    @Override
    public void onDiscard(final RegionReliefWork.Reason reason) {
        if (!this.onOwnerThread()) {
            this.dropOffRegion("the discard");
            return;
        }
        this.finish(ReliefOutcome.rejected(this.ranOn(), this.cancelled.get()
            ? ReliefOutcome.Reason.CANCELLED
            : reasonOf(reason)));
    }

    /**
     * Takes the one and only terminal decision for this request.
     *
     * @param outcome the outcome to report
     */
    private void finish(final ReliefOutcome<R> outcome) {
        if (!this.terminated.compareAndSet(false, true)) {
            return;
        }
        this.execution = outcome.execution();
        if (!this.request.plugin().isEnabled()) {
            // the plugin went away while the request was in flight: there is no safe state for the
            // callback to touch any more, so the request ends without one
            LOGGER.log(System.Logger.Level.DEBUG,
                "relief request '" + this.request.label() + "' finished after its plugin was disabled");
            return;
        }
        try {
            this.request.complete().accept(outcome);
        } catch (final Throwable handlerFailure) {
            LOGGER.log(System.Logger.Level.WARNING,
                "the completion handler of relief request '" + this.request.label() + "' threw", handlerFailure);
        }
    }

    /**
     * Ends the request because its terminal state arrived on a thread the callback must not run on.
     *
     * @param what the part of the notification that was dropped
     */
    private void dropOffRegion(final String what) {
        if (!this.terminated.compareAndSet(false, true)) {
            return;
        }
        this.execution = this.ranOn();
        LOGGER.log(System.Logger.Level.WARNING,
            "relief request '" + this.request.label() + "' could not deliver " + what
                + " on the region thread; it was dropped instead of running the callback off-region");
    }

    private boolean onOwnerThread() {
        return Thread.currentThread() == this.ownerThread;
    }

    private boolean expired() {
        return this.budgetNanos != Long.MAX_VALUE && System.nanoTime() - this.startedAtNanos > this.budgetNanos;
    }

    /**
     * Returns where the body of this request ran, or that it never ran.
     *
     * @return the execution verdict, never {@code null}
     */
    private ReliefExecution ranOn() {
        if (!this.bodyStarted) {
            return ReliefExecution.REFUSED;
        }
        return this.bodyOnOwnerThread ? ReliefExecution.INLINE : ReliefExecution.ASYNC;
    }

    private static ReliefOutcome.Reason reasonOf(final RegionReliefWork.Reason reason) {
        return switch (reason) {
            case STALE -> ReliefOutcome.Reason.STALE;
            case EXPIRED -> ReliefOutcome.Reason.EXPIRED;
            case CANCELLED -> ReliefOutcome.Reason.CANCELLED;
            case DROPPED -> ReliefOutcome.Reason.DROPPED;
        };
    }

    /**
     * The plugin-facing view of one submission.
     *
     * <p>Every answer comes from the submission itself; the view exists so the work object the relief
     * service runs - which has an applicator and a discard path - never reaches the plugin's hands.
     */
    private final class Handle implements ReliefHandle {

        @Override
        public ReliefExecution execution() {
            return ReliefSubmission.this.execution;
        }

        @Override
        public String label() {
            return ReliefSubmission.this.request.label();
        }

        @Override
        public boolean cancel() {
            return ReliefSubmission.this.cancel();
        }

        @Override
        public boolean isCancelled() {
            return ReliefSubmission.this.cancelled.get();
        }

        @Override
        public boolean isDone() {
            return ReliefSubmission.this.terminated.get();
        }
    }

    private static long nanos(final Duration budget) {
        try {
            return budget.toNanos();
        } catch (ArithmeticException _) {
            // a budget longer than two centuries is an unbounded one
            return Long.MAX_VALUE;
        }
    }

    private static boolean exhausted(final ReliefRequest<?, ?> request) {
        final @Nullable Duration budget = request.waitBudget();
        return budget != null && budget.isZero();
    }
}
