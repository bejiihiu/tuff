package kz.bejiihiu.tuff.async.gen;

import ca.spottedleaf.concurrentutil.executor.PrioritisedExecutor;
import ca.spottedleaf.concurrentutil.util.Priority;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import kz.bejiihiu.tuff.compute.ComputeTaskHandle;
import org.jspecify.annotations.Nullable;

/**
 * One generation stage, as Moonrise sees it.
 *
 * <p>The task is a contract object, not a thread: Moonrise creates it, may change its priority and
 * sub-order, queues it, and may cancel it. Whichever of the two paths it finally takes - a rented
 * compute worker or Moonrise's own queue - the body runs through the same wrapper, and that wrapper
 * owns the single transition from "not started" to "started".
 *
 * <p>The gate is not a convenience. Moonrise's cancellation contract is
 * {@code if (generateTask.cancel()) complete(null, null)}: a cancel that returns {@code true} makes
 * the chunk system complete the stage, and a body that then also completes it throws
 * {@code IllegalStateException("Already completed")}, which the chunk system turns into an
 * unrecoverable failure and a crash report. The compute engine, on the other hand, reports a cancel
 * of a running task as successful because it only sets a cooperative flag. So the adapter must
 * decide "did the body start" itself, once, with a compare and set, and both {@link #cancel()} and
 * the wrapper must lose to each other rather than both winning.
 *
 * <p>Everything Moonrise reads after the start ({@code getPriority}, {@code getSubOrder},
 * {@code getPriorityState}) reports the completing values, matching leafpile's own tasks.
 */
final class RentedPrioritisedTask implements PrioritisedExecutor.PrioritisedTask {

    private final RentedChunkExecutor owner;
    private final Runnable body;

    /**
     * Whether this task may run on a rented worker.
     *
     * <p>{@code true} only for the two argument create path. A task that has to hold an area lock is
     * never rented, whatever the engine could do with it.
     */
    private final boolean rent;

    private final AtomicBoolean claimed = new AtomicBoolean();
    private final AtomicBoolean queued = new AtomicBoolean();
    private final Runnable gated;

    private volatile long subOrder;
    private volatile long stream;
    private volatile Priority priority;
    private volatile @Nullable ComputeTaskHandle<Boolean> handle;
    private volatile PrioritisedExecutor.@Nullable PrioritisedTask delegated;

    /**
     * Creates a task.
     *
     * @param owner    adapter that created it
     * @param body     Moonrise stage body
     * @param priority initial priority
     * @param subOrder sub-order it was created with
     * @param stream   stream id it was created with
     * @param rent     whether the body may run on a rented compute worker
     * @throws NullPointerException     if a reference is {@code null}
     * @throws IllegalArgumentException if the priority cannot schedule work
     */
    RentedPrioritisedTask(
        final RentedChunkExecutor owner,
        final Runnable body,
        final Priority priority,
        final long subOrder,
        final long stream,
        final boolean rent
    ) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.body = Objects.requireNonNull(body, "body");
        this.priority = check(priority);
        this.subOrder = subOrder;
        this.stream = stream;
        this.rent = rent;
        this.gated = this::runGated;
    }

    @Override
    public PrioritisedExecutor getExecutor() {
        return this.owner;
    }

    @Override
    public boolean queue() {
        if (!this.queued.compareAndSet(false, true)) {
            return false;
        }
        if (this.claimed.get()) {
            return false;
        }
        if (this.rent && this.owner.canRent()) {
            // the monitor pairs this submission with handBack(): the drain must never see a task in
            // the accepted set before its handle exists, or it would settle a task it cannot reach
            synchronized (this) {
                this.owner.acceptedQueued(this);
                final @Nullable ComputeTaskHandle<Boolean> rented =
                    this.owner.enqueueRented(this.gated, this.priority, this::requeueAfterEngineCancellation);
                if (rented != null) {
                    this.handle = rented;
                    return true;
                }
                this.owner.acceptedSettled(this);
            }
        }
        this.delegate();
        return true;
    }

    @Override
    public boolean isQueued() {
        return this.queued.get() && !this.claimed.get();
    }

    @Override
    public boolean cancel() {
        if (!this.claimed.compareAndSet(false, true)) {
            return false;
        }
        this.owner.acceptedSettled(this);
        // the gate already guarantees the body never runs; cancelling the engine side is best effort
        // and only frees the queue slot earlier
        final @Nullable ComputeTaskHandle<Boolean> rented = this.handle;
        if (rented != null) {
            rented.cancel();
        }
        final PrioritisedExecutor.@Nullable PrioritisedTask queuedTask = this.delegated;
        if (queuedTask != null) {
            queuedTask.cancel();
        }
        this.owner.cancelledBeforeStart();
        return true;
    }

    @Override
    public boolean execute() {
        if (!this.claimed.compareAndSet(false, true)) {
            return false;
        }
        this.owner.acceptedSettled(this);
        this.owner.bodyStarted();
        try {
            this.body.run();
        } finally {
            this.owner.bodyFinished();
        }
        return true;
    }

    @Override
    public Priority getPriority() {
        return this.claimed.get() ? Priority.COMPLETING : this.priority;
    }

    @Override
    public boolean setPriority(final Priority priority) {
        final Priority target = check(priority);
        if (this.claimed.get() || this.priority == target) {
            return false;
        }
        final @Nullable ComputeTaskHandle<Boolean> rented = this.handle;
        if (rented != null) {
            // the engine moves the queued entry, keeping its sequence and submission timestamp, so
            // the wait this task already earned is not thrown away
            if (!rented.setPriority(this.owner.policy().computePriority(target))) {
                return false;
            }
            this.owner.priorityMoved();
        }
        this.priority = target;
        final PrioritisedExecutor.@Nullable PrioritisedTask queuedTask = this.delegated;
        if (queuedTask != null) {
            queuedTask.setPriority(target);
        }
        return true;
    }

    @Override
    public boolean raisePriority(final Priority priority) {
        final Priority target = check(priority);
        if (this.claimed.get() || this.priority.isHigherOrEqualPriority(target)) {
            return false;
        }
        return this.setPriority(target);
    }

    @Override
    public boolean lowerPriority(final Priority priority) {
        final Priority target = check(priority);
        if (this.claimed.get() || this.priority.isLowerOrEqualPriority(target)) {
            return false;
        }
        return this.setPriority(target);
    }

    @Override
    public long getSubOrder() {
        return this.claimed.get() ? 0L : this.subOrder;
    }

    @Override
    public boolean setSubOrder(final long subOrder) {
        if (this.claimed.get() || this.subOrder == subOrder) {
            return false;
        }
        this.subOrder = subOrder;
        final PrioritisedExecutor.@Nullable PrioritisedTask queuedTask = this.delegated;
        if (queuedTask != null) {
            queuedTask.setSubOrder(subOrder);
        }
        return true;
    }

    @Override
    public boolean raiseSubOrder(final long subOrder) {
        if (this.claimed.get() || this.subOrder >= subOrder) {
            return false;
        }
        return this.setSubOrder(subOrder);
    }

    @Override
    public boolean lowerSubOrder(final long subOrder) {
        if (this.claimed.get() || this.subOrder <= subOrder) {
            return false;
        }
        return this.setSubOrder(subOrder);
    }

    @Override
    public long getStream() {
        return this.claimed.get() ? 0L : this.stream;
    }

    @Override
    public boolean setStream(final long stream) {
        if (this.claimed.get() || this.stream == stream) {
            return false;
        }
        this.stream = stream;
        final PrioritisedExecutor.@Nullable PrioritisedTask queuedTask = this.delegated;
        if (queuedTask != null) {
            queuedTask.setStream(stream);
        }
        return true;
    }

    @Override
    public boolean setPrioritySubOrderStream(final Priority priority, final long subOrder, final long stream) {
        final Priority target = check(priority);
        if (this.claimed.get()) {
            return false;
        }
        if (this.priority == target && this.subOrder == subOrder && this.stream == stream) {
            return false;
        }
        if (this.priority != target) {
            this.setPriority(target);
        }
        if (this.subOrder != subOrder) {
            this.setSubOrder(subOrder);
        }
        if (this.stream != stream) {
            this.setStream(stream);
        }
        return true;
    }

    @Override
    public PrioritisedExecutor.@Nullable PriorityState getPriorityState() {
        if (this.claimed.get()) {
            return null;
        }
        return new PrioritisedExecutor.PriorityState(this.priority, this.subOrder, this.stream);
    }

    /**
     * Runs the Moonrise body exactly once.
     *
     * <p>A call that lost the gate means a cancel claimed the task between the engine claiming the
     * entry and this wrapper running; the body must not run, and the engine's task is completed as
     * usual so no quota slot is leaked.
     */
    private void runGated() {
        if (!this.claimed.compareAndSet(false, true)) {
            this.owner.acceptedSettled(this);
            this.owner.startedAfterCancel();
            return;
        }
        this.owner.acceptedSettled(this);
        this.owner.bodyStarted();
        try {
            this.body.run();
        } finally {
            this.owner.bodyFinished();
        }
    }

    /**
     * Puts this task back on Moonrise's queue while it is still waiting in the engine queue.
     *
     * <p>The shutdown drain calls this for every accepted submission it did not manage to wait for.
     * A cancellation of a queued engine task completes the handle's future, and the adapter's
     * completion handler is what re-queues the body - the same path a dropped engine takes. A task
     * that started in the meantime loses the hand-back and keeps running, which is exactly the gate's
     * rule.
     *
     * @return {@code true} if the engine still owned the queued task and was asked to drop it
     */
    boolean handBack() {
        if (this.claimed.get()) {
            this.owner.acceptedSettled(this);
            return false;
        }
        synchronized (this) {
            final @Nullable ComputeTaskHandle<Boolean> rented = this.handle;
            if (rented == null) {
                // queue() still holds the monitor, so the submission has not happened yet; it stays
                // in the set and the drain reports the gap instead of pretending the task is gone
                return false;
            }
            if (!rented.cancel()) {
                // it started or the engine already dropped it; the wrapper or the completion settles
                this.owner.acceptedSettled(this);
                return false;
            }
            return true;
        }
    }

    /**
     * Puts the body on Moonrise's own queue after the compute engine dropped it.
     *
     * <p>The engine cancels queued work on shutdown and when a consumer is unregistered. Without
     * this hand-back the stage chain would stop at that point: the chunk holder would still hold the
     * generation task, neighbours would still wait for it and the save would never see the chunk.
     */
    private void requeueAfterEngineCancellation() {
        this.owner.acceptedSettled(this);
        if (this.claimed.get()) {
            return;
        }
        this.owner.requeued();
        try {
            this.delegate();
        } catch (IllegalStateException _) {
            // the fallback is gone too, which only happens at the very end of the shutdown; the
            // chunk scheduler is waiting for exactly this adapter and will log the timeout itself
            this.owner.rejected();
        }
    }

    /**
     * Creates the Moonrise task and queues it.
     *
     * <p>Never runs the body. That is the whole fallback contract: a queue submission on the caller's
     * thread, exactly like the code did before the adapter existed.
     */
    private void delegate() {
        if (this.claimed.get()) {
            return;
        }
        final PrioritisedExecutor.PrioritisedTask task =
            this.owner.fallback().createTask(this.gated, this.priority, this.subOrder, this.stream);
        this.delegated = task;
        this.owner.fallbackQueued();
        task.queue();
    }

    /**
     * Validates a priority the same way leafpile does.
     *
     * @param priority priority to check
     * @return the priority
     * @throws IllegalArgumentException if it cannot schedule work
     */
    private static Priority check(final Priority priority) {
        if (!Priority.isValidPriority(priority)) {
            throw new IllegalArgumentException("Invalid priority " + priority);
        }
        return priority;
    }

    @Override
    public String toString() {
        return "RentedPrioritisedTask[rent=" + this.rent
            + ", queued=" + this.queued.get()
            + ", started=" + this.claimed.get()
            + ", priority=" + this.priority
            + ", subOrder=" + this.subOrder
            + ", stream=" + this.stream
            + ']';
    }
}
