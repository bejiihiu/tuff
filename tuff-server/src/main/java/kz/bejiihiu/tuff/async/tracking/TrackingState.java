package kz.bejiihiu.tuff.async.tracking;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * The slot a tracked entity uses to hold one plan between the tick it was captured in and the tick it
 * is applied in.
 *
 * <p>One slot, not a queue. A second plan for the same entity describes a tick that no longer exists:
 * the entity has moved again, and the plan's packets carry a position the client would then have to be
 * corrected out of. So while a plan is on its way the entity simply runs vanilla's block on the region,
 * which is the same work the plan describes and is correct by construction.
 *
 * <p>The tick is two calls on the region thread, in this order:
 * <ol>
 *     <li>{@link #applyPending} at the very top of the tracker tick, before anything of this tick
 *     touches the entity - the update counter is the staleness key, and the interpolation step below
 *     may advance it;</li>
 *     <li>{@link #tick} after the interpolation step, which is the state the capture has to describe.</li>
 * </ol>
 *
 * <p>The second call takes the result of the first as an argument instead of looking at the slot again.
 * That is deliberate: a dropped plan has to turn this tick into the region's own work, or the update
 * counter loses the increment of the tick it described, and the whole update interval drifts with it.
 * Reading the slot twice is exactly how that branch goes dead.
 *
 * <p>There is no sequence number and no reorder buffer. Wire order is decided by the order the region
 * calls {@code connection.send}, which is the order it iterates its tracked entities, and the region
 * applies plans in that same iteration. A plan that arrives while its entity's slot is already past is
 * dropped, and the region does the work inline in that slot - the vanilla packet still lands in the
 * vanilla position of the stream.
 *
 * <p>Only the slot crosses a thread boundary: written once by the callback of the compute future, taken
 * once by {@link #applyPending}. The reference is atomic so a plan published between the read and the
 * clear of the old one stays in the slot for the next tick instead of being lost uncounted.
 */
public final class TrackingState {

    /**
     * How many ticks a plan may wait for its slot before it is useless.
     *
     * <p>Applying one tick late is the design; applying three ticks late means the entity's own viewers
     * have already been corrected by an inline tick, so the plan would only replay an old position.
     */
    public static final int MAX_PLAN_AGE_TICKS = 3;

    private final AtomicReference<Pending> pending = new AtomicReference<>();

    private volatile @Nullable CompletableFuture<TrackingUpdate> inFlight;

    private volatile boolean failed;

    /**
     * Applies the plan that is waiting for its slot.
     *
     * <p>Called at the very top of the tracker tick, before the interpolation step and before the update
     * interval may advance the entity's counter: the counter is the staleness key, and a tick that
     * advanced it between the capture and the slot means the plan describes a tick that is gone.
     *
     * <p>A gate calls it too, after the last tick of a run, so its stream can be compared against the
     * reference without the one plan that is still in flight.
     *
     * @param subject entity the plan belongs to
     * @param tick    game time of the region
     * @return whether there was a plan and whether it was used
     */
    public Slot applyPending(final TrackingSubject subject, final long tick) {
        final @Nullable Pending plan = this.pending.getAndSet(null);
        if (plan == null) {
            return Slot.NOTHING;
        }
        final TrackingSubject.Outcome outcome = subject.apply(plan.captured(), plan.update(), tick);
        if (outcome != TrackingSubject.Outcome.APPLIED) {
            TrackingMetrics.stale(outcome);
            return Slot.DROPPED;
        }
        TrackingMetrics.applied(plan.update());
        return Slot.APPLIED;
    }

    /**
     * Runs the capture half of one tracker tick for one entity.
     *
     * <p>Called after {@link #applyPending} and after the interpolation step of this tick, so the
     * capture describes the state the entity is in right now.
     *
     * @param subject entity the tick belongs to
     * @param tick    game time of the region
     * @param pool    pool captures are handed to
     * @param applied what {@link #applyPending} did in this tick
     * @return {@code true} when the region must not run its own block for this entity
     */
    public boolean tick(
        final TrackingSubject subject,
        final long tick,
        final TrackingPool pool,
        final Slot applied
    ) {
        if (applied == Slot.DROPPED) {
            // the plan of the previous tick could not be used, so this tick is the region's: vanilla's
            // block sends the packets of this tick and advances the update counter, which the dropped
            // plan must not skip. The failure of an older submission is bread too
            this.failed = false;
            return false;
        }
        if (this.failed) {
            // the pool could not produce the plan of the previous tick, so this tick is the region's
            this.failed = false;
            return false;
        }
        final TrackingSubject.Eligibility eligibility = subject.eligibility();
        if (eligibility != TrackingSubject.Eligibility.READY) {
            TrackingMetrics.inline(eligibility);
            return false;
        }
        final @Nullable CompletableFuture<TrackingUpdate> inFlight = this.inFlight;
        if (inFlight != null && !inFlight.isDone()) {
            // the previous tick's plan is still being computed: this tick is somebody else's work
            TrackingMetrics.awaiting();
            return false;
        }
        final TrackingInput input = subject.capture(tick);
        final @Nullable CompletableFuture<TrackingUpdate> future;
        try {
            future = pool.submit(input);
        } catch (final RuntimeException _) {
            // refused by the queue, the consumer limit or a shutdown: nothing reached the pool
            TrackingMetrics.rejected();
            return false;
        }
        if (future == null) {
            // nowhere to send it: no engine, or the engine is not running
            TrackingMetrics.rejected();
            return false;
        }
        subject.commitCapture();
        TrackingMetrics.submitted();
        this.inFlight = future.whenComplete((update, failure) -> {
            if (failure != null || update == null) {
                TrackingMetrics.failed();
                this.failed = true;
                return;
            }
            this.pending.set(new Pending(input, update));
        });
        return true;
    }

    /**
     * Waits for the plan that is currently being computed.
     *
     * <p>Only a gate calls this: it steps the pipeline deterministically by submitting and waiting once,
     * so the next tick applies. The tick path never blocks.
     *
     * @param timeout how long to wait
     * @return {@code true} when nothing is in flight any more
     * @throws InterruptedException if the wait was interrupted
     */
    public boolean awaitIdle(final Duration timeout) throws InterruptedException {
        final @Nullable CompletableFuture<TrackingUpdate> future = this.inFlight;
        if (future == null) {
            return true;
        }
        try {
            future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (final TimeoutException _) {
            return false;
        } catch (final ExecutionException _) {
            // the task failed; the counter has it and the region falls back on the next tick
            return true;
        }
    }

    /**
     * What happened to the plan a tick inherited from the one before.
     */
    public enum Slot {

        /** There was no plan waiting. */
        NOTHING,

        /** The plan was sent and its state adopted. */
        APPLIED,

        /** The plan arrived but could not be used, so this tick belongs to the region. */
        DROPPED
    }

    /**
     * One capture and the plan that came back for it.
     *
     * <p>The capture is kept because the application compares against it: a viewer that started
     * tracking in between, or a sync demand raised after it, makes the plan unusable.
     *
     * @param captured what the region copied out
     * @param update   what the worker computed from it
     */
    private record Pending(TrackingInput captured, TrackingUpdate update) {
    }
}
