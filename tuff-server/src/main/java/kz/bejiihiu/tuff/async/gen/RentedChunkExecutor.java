package kz.bejiihiu.tuff.async.gen;

import ca.spottedleaf.concurrentutil.executor.PrioritisedExecutor;
import ca.spottedleaf.concurrentutil.util.Priority;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeConsumer;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeRejectedException;
import kz.bejiihiu.tuff.compute.ComputeRequest;
import kz.bejiihiu.tuff.compute.ComputeShutdownException;
import kz.bejiihiu.tuff.compute.ComputeTaskHandle;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerMetrics;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import org.jspecify.annotations.Nullable;

/**
 * Moonrise's generation executor, backed by the Tuff compute pool.
 *
 * <p>One adapter is installed per chunk system (one world). It keeps Moonrise's own executor as the
 * fallback and decides per task whether the body may run on a rented compute worker:
 *
 * <ul>
 *     <li>{@link #createTask(Runnable, Priority)} - the path Moonrise uses for
 *     {@code moonrise$isParallelCapable()} statuses - is rented;</li>
 *     <li>{@link #createTask(Runnable, Priority, long, long)} - the path
 *     {@code AreaDependentQueue} uses for everything that holds an area lock (FEATURES, SPAWN and,
 *     through Starlight, LIGHT) - is never rented. Those stages are the ones that can write into a
 *     neighbour chunk, and keeping them on Moonrise is what keeps the write radius guarantee and
 *     the far-chunk guard true.</li>
 * </ul>
 *
 * <p>The adapter never runs a body inline. {@code queue()} can be called from a region tick thread
 * (ticket updates schedule the next stage there), so every refusal - engine absent, engine
 * shutting down, queue full, consumer refused, adapter halted - has to end in Moonrise's own queue,
 * which is exactly what happened before the adapter existed.
 *
 * <p>The absolute rented capacity is the compute consumer of {@link ChunkGenPolicy}. Accounting for
 * the Moonrise pool itself does not move: {@code chunk-worker} stays a deduction of the remaining
 * budget and is never granted, so the same worker cannot be counted twice.
 */
public final class RentedChunkExecutor implements ChunkGenExecutor {

    private static final System.Logger LOG = System.getLogger(RentedChunkExecutor.class.getName());

    /**
     * Diagnostic label of one submitted task, short because it ends up in handles and stack dumps.
     */
    private static final String TASK_LABEL = "chunk-gen";

    private final ChunkGenPolicy policy;
    private final PrioritisedExecutor fallback;
    private final Runnable haltFallback;
    private final BooleanSupplier fallbackActive;
    private final String label;
    private final Supplier<@Nullable AsyncComputeScheduler> engineSource;
    private final IntSupplier moonriseWorkers;

    /**
     * Bodies currently running on a rented worker or on the fallback through this adapter.
     *
     * <p>This is what keeps {@link #isActive()} true while the compute pool is doing the work, which
     * is what the chunk system's halt wait needs to see.
     */
    private final AtomicInteger inFlight = new AtomicInteger();

    /**
     * Tasks the engine accepted but that have not started, been cancelled or been handed back yet.
     *
     * <p>{@link #inFlight} only covers bodies that already run, so the shutdown drain would return
     * while the engine queue still held stage work. This set is what makes that work visible; the
     * task removes itself on the first of those four transitions.
     */
    private final Set<RentedPrioritisedTask> accepted = ConcurrentHashMap.newKeySet();

    private final AtomicBoolean halted = new AtomicBoolean();

    private final LongAdder createdCount = new LongAdder();
    private final LongAdder executedCount = new LongAdder();
    private final LongAdder rentedCount = new LongAdder();
    private final LongAdder fallbackCount = new LongAdder();
    private final LongAdder rejectedCount = new LongAdder();
    private final LongAdder degradedCount = new LongAdder();
    private final LongAdder priorityMoveCount = new LongAdder();
    private final LongAdder cancelledBeforeStartCount = new LongAdder();
    private final LongAdder startedAfterCancelCount = new LongAdder();

    /**
     * Engine the last successful submission resolved to.
     *
     * <p>Cached because {@code queue()} runs on a region thread and the engine reference does not
     * change during normal operation. It is re-resolved whenever the cached one stops running, so a
     * restarted engine is picked up without keeping a dead reference.
     */
    private volatile @Nullable AsyncComputeScheduler cachedEngine;

    private volatile @Nullable ComputeConsumer consumer;
    private volatile int limit = -1;

    /**
     * Creates an adapter.
     *
     * <p>Package visibility is deliberate: {@link TuffChunkGen} owns the registration and the
     * process wide sub-order, and a second entry point would let a caller build an adapter that the
     * shutdown drain does not know about.
     *
     * @param policy          consumer, limit and priority mapping
     * @param fallback        Moonrise's own executor, never halted by this constructor
     * @param haltFallback    takes the fallback out of the pool, exactly like the chunk scheduler did
     * @param fallbackActive  whether the fallback still owns queued or running work
     * @param label           world name used in diagnostics
     * @param engineSource    where the compute engine comes from, {@code null} when it is not running
     * @param moonriseWorkers size of Moonrise's worker pool, used for the automatic limit
     * @throws NullPointerException if a reference is {@code null}
     */
    RentedChunkExecutor(
        final ChunkGenPolicy policy,
        final PrioritisedExecutor fallback,
        final Runnable haltFallback,
        final BooleanSupplier fallbackActive,
        final String label,
        final Supplier<@Nullable AsyncComputeScheduler> engineSource,
        final IntSupplier moonriseWorkers
    ) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.fallback = Objects.requireNonNull(fallback, "fallback");
        this.haltFallback = Objects.requireNonNull(haltFallback, "haltFallback");
        this.fallbackActive = Objects.requireNonNull(fallbackActive, "fallbackActive");
        this.label = Objects.requireNonNull(label, "label");
        this.engineSource = Objects.requireNonNull(engineSource, "engineSource");
        this.moonriseWorkers = Objects.requireNonNull(moonriseWorkers, "moonriseWorkers");
    }

    /**
     * Returns the policy this adapter was built with.
     *
     * @return the policy
     */
    public ChunkGenPolicy policy() {
        return this.policy;
    }

    /**
     * Returns the world label, for reports.
     *
     * @return the label
     */
    public String label() {
        return this.label;
    }

    /**
     * Returns Moonrise's executor that everything unrentable falls back to.
     *
     * @return the fallback executor
     */
    public PrioritisedExecutor fallback() {
        return this.fallback;
    }

    @Override
    public long getTotalTasksScheduled() {
        return this.fallback.getTotalTasksScheduled() + this.createdCount.sum();
    }

    @Override
    public long getTotalTasksExecuted() {
        return this.fallback.getTotalTasksExecuted() + this.executedCount.sum();
    }

    @Override
    public long generateNextSubOrder() {
        return TuffChunkGen.nextSubOrder();
    }

    @Override
    public boolean executeTask() {
        // nobody calls this on an adapter - it has no queue of its own - but the contract says it
        // executes the next available task, and the only tasks this object owns are in the fallback
        return this.fallback.executeTask();
    }

    @Override
    public boolean shutdown() {
        return this.fallback.shutdown();
    }

    @Override
    public boolean isShutdown() {
        return this.fallback.isShutdown();
    }

    @Override
    public PrioritisedExecutor.@Nullable PrioritisedTask queueTask(final Runnable task) {
        return this.queueTask(task, Priority.NORMAL);
    }

    @Override
    public PrioritisedExecutor.@Nullable PrioritisedTask queueTask(final Runnable task, final Priority priority) {
        final PrioritisedExecutor.PrioritisedTask created = this.createTask(task, priority);
        created.queue();
        return created;
    }

    @Override
    public PrioritisedExecutor.@Nullable PrioritisedTask queueTask(
        final Runnable task,
        final Priority priority,
        final long subOrder,
        final long stream
    ) {
        final PrioritisedExecutor.PrioritisedTask created = this.createTask(task, priority, subOrder, stream);
        created.queue();
        return created;
    }

    @Override
    public PrioritisedExecutor.@Nullable PrioritisedTask createTask(final Runnable task) {
        return this.createTask(task, Priority.NORMAL);
    }

    @Override
    public PrioritisedExecutor.@Nullable PrioritisedTask createTask(final Runnable task, final Priority priority) {
        this.createdCount.increment();
        // the direct path: Moonrise only takes it for statuses that are parallel capable, which is
        // exactly the set that is allowed to run without an area lock
        return new RentedPrioritisedTask(this, task, priority, this.generateNextSubOrder(), 0L, true);
    }

    @Override
    public PrioritisedExecutor.@Nullable PrioritisedTask createTask(
        final Runnable task,
        final Priority priority,
        final long subOrder,
        final long stream
    ) {
        this.createdCount.increment();
        // the four argument call is only made by AreaDependentQueue; renting it is stage two
        return new RentedPrioritisedTask(this, task, priority, subOrder, stream, false);
    }

    @Override
    public void halt() {
        if (!this.halted.compareAndSet(false, true)) {
            return;
        }
        // the fallback is where the queued remainder lives; halting it is what the chunk scheduler
        // always did at this point, and it also stops it from receiving anything after this returns
        this.haltFallback.run();
        TuffChunkGen.forget(this);
    }

    @Override
    public boolean isActive() {
        return this.inFlight.get() > 0 || this.fallbackActive.getAsBoolean();
    }

    /**
     * Checks whether a new task may be submitted to the compute engine.
     *
     * <p>{@code false} is not an error: it means the task goes to the fallback queue exactly like it
     * did before this adapter existed. That covers a server that is still starting, a rented pool
     * that has already stopped and the shutdown window in which the rental is closed.
     *
     * @return {@code true} if a rental may be attempted
     */
    boolean canRent() {
        return !this.halted.get() && !TuffChunkGen.rentalClosed() && this.liveEngine() != null;
    }

    /**
     * Submits one body to the compute engine.
     *
     * <p>Returns {@code null} when the engine refused or cannot take the work, and the caller then
     * has to use {@link #fallback()}. A submission that was accepted but later cancelled before it
     * started is handed back through {@code onEngineCancelled}, which must re-queue the body on the
     * fallback: the chunk system's stage chain cannot be abandoned because the compute pool went
     * down or the consumer was unregistered.
     *
     * @param gated             body wrapper that owns the exactly once gate
     * @param moonrisePriority  priority of the stage, mapped before submission
     * @param onEngineCancelled called when the accepted submission never ran
     * @return the accepted handle, or {@code null} when the caller must fall back
     */
    @Nullable ComputeTaskHandle<Boolean> enqueueRented(
        final Runnable gated,
        final Priority moonrisePriority,
        final Runnable onEngineCancelled
    ) {
        final @Nullable AsyncComputeScheduler engine = this.liveEngine();
        if (engine == null || !this.ensureConsumer(engine)) {
            return null;
        }
        final ComputePriority computePriority;
        try {
            computePriority = this.policy.computePriority(moonrisePriority);
        } catch (IllegalArgumentException _) {
            this.rejectedCount.increment();
            return null;
        }
        try {
            final ComputeTaskHandle<Boolean> handle = engine.enqueue(new ComputeRequest<>(
                this.policy.consumerId(),
                ComputeTaskType.CHUNK_GENERATION,
                computePriority,
                () -> {
                    gated.run();
                    // the engine rejects a null result, and the body has no value to hand back
                    return Boolean.TRUE;
                },
                TASK_LABEL
            ));
            this.rentedCount.increment();
            handle.future().whenComplete((value, failure) -> {
                if (failure != null) {
                    onEngineCancelled.run();
                }
            });
            return handle;
        } catch (ComputeRejectedException | ComputeShutdownException refused) {
            this.rejectedCount.increment();
            this.degradedCount.increment();
            LOG.log(System.Logger.Level.DEBUG, () -> "chunk generation rental refused, falling back to Moonrise: "
                + this.label + ": " + refused.getMessage());
            return null;
        } catch (RuntimeException broken) {
            this.rejectedCount.increment();
            this.degradedCount.increment();
            LOG.log(System.Logger.Level.WARNING, "chunk generation rental failed to submit, falling back to Moonrise: "
                + this.label, broken);
            return null;
        }
    }

    /**
     * Returns a snapshot of this adapter.
     *
     * <p>Gauges come from the engine's consumer metrics, which is the same snapshot the command
     * report reads; counters come from this adapter's own adders.
     *
     * @return the snapshot
     */
    public ChunkGenStats snapshot() {
        final @Nullable AsyncComputeScheduler engine = this.cachedEngine;
        int resolvedLimit = Math.max(0, this.limit);
        int active = 0;
        int queued = 0;
        if (engine != null) {
            final Optional<ConsumerMetrics> metrics = engine.metrics().consumer(this.policy.consumerId());
            if (metrics.isPresent()) {
                final ConsumerMetrics snapshot = metrics.get();
                resolvedLimit = snapshot.concurrencyLimit();
                active = snapshot.activeTasks();
                queued = snapshot.queuedTasks();
            }
        }
        return new ChunkGenStats(
            1,
            resolvedLimit,
            active,
            queued,
            this.rentedCount.sum(),
            this.fallbackCount.sum(),
            this.rejectedCount.sum(),
            this.degradedCount.sum(),
            this.priorityMoveCount.sum(),
            this.cancelledBeforeStartCount.sum(),
            this.startedAfterCancelCount.sum()
        );
    }

    int inFlight() {
        return this.inFlight.get();
    }

    /**
     * Counts the accepted submissions that are still waiting in the engine queue.
     *
     * @return tasks handed to the engine that have not started, finished or been handed back
     */
    int accepted() {
        return this.accepted.size();
    }

    /**
     * Remembers a submission that is about to be offered to the engine.
     *
     * <p>Registered before the submission on purpose: a body may run on a worker before
     * {@code enqueue} returns its handle, and a registration after the fact would then leak an entry
     * that never leaves the set again.
     *
     * @param task task being submitted
     */
    void acceptedQueued(final RentedPrioritisedTask task) {
        this.accepted.add(task);
    }

    /**
     * Forgets a submission that started, was cancelled, was refused or was handed back.
     *
     * @param task task that left the engine queue
     */
    void acceptedSettled(final RentedPrioritisedTask task) {
        this.accepted.remove(task);
    }

    /**
     * Hands every accepted-but-not-started submission back to Moonrise's queue.
     *
     * <p>Called by the shutdown drain when the wait runs out: a cancellation of a queued engine task
     * completes its future, and the adapter's completion handler then queues the body on the fallback,
     * so the stage chain continues after the compute workers are gone.
     *
     * @return tasks that were still pending after the hand-back attempt
     */
    int handBackAccepted() {
        for (final RentedPrioritisedTask task : List.copyOf(this.accepted)) {
            task.handBack();
        }
        return this.accepted.size();
    }

    void bodyStarted() {
        this.inFlight.incrementAndGet();
        this.executedCount.increment();
    }

    void bodyFinished() {
        this.inFlight.decrementAndGet();
    }

    void fallbackQueued() {
        this.fallbackCount.increment();
    }

    void requeued() {
        this.degradedCount.increment();
    }

    void rejected() {
        this.rejectedCount.increment();
        this.degradedCount.increment();
    }

    void priorityMoved() {
        this.priorityMoveCount.increment();
    }

    void cancelledBeforeStart() {
        this.cancelledBeforeStartCount.increment();
    }

    void startedAfterCancel() {
        this.startedAfterCancelCount.increment();
    }

    /**
     * Resolves the engine that is running right now.
     *
     * @return the running engine, or {@code null} when there is none
     */
    private @Nullable AsyncComputeScheduler liveEngine() {
        final @Nullable AsyncComputeScheduler cached = this.cachedEngine;
        if (cached != null && cached.state() == AsyncComputeScheduler.SchedulerState.RUNNING) {
            return cached;
        }
        final @Nullable AsyncComputeScheduler fresh = this.engineSource.get();
        if (fresh == null || fresh.state() != AsyncComputeScheduler.SchedulerState.RUNNING) {
            this.cachedEngine = null;
            return null;
        }
        this.cachedEngine = fresh;
        return fresh;
    }

    /**
     * Makes sure the consumer exists and resolves the effective limit.
     *
     * <p>A consumer the engine already knows - one registered from the configuration file - is kept
     * as it is, because that is the operator's policy. Only an absent one is registered here, with
     * an absolute limit.
     *
     * @param engine running engine
     * @return {@code true} when the consumer exists and may run work
     */
    private boolean ensureConsumer(final AsyncComputeScheduler engine) {
        final @Nullable ComputeConsumer known = this.consumer;
        if (known != null && engine.consumer(this.policy.consumerId()).isPresent()) {
            return this.limit > 0;
        }
        try {
            final Optional<ComputeConsumer> existing = engine.consumer(this.policy.consumerId());
            final ComputeConsumer resolved;
            if (existing.isPresent()) {
                resolved = existing.get();
            } else {
                final int resolvedLimit = this.policy.resolveLimit(this.moonriseWorkers.getAsInt());
                resolved = engine.registerConsumer(ComputeConsumer.of(
                    this.policy.consumerId(),
                    Set.of(ComputeTaskType.CHUNK_GENERATION),
                    ComputePriority.CRITICAL,
                    this.policy.consumerPolicy(resolvedLimit)
                ));
            }
            this.consumer = resolved;
            this.limit = engine.metrics()
                .consumer(this.policy.consumerId())
                .map(ConsumerMetrics::concurrencyLimit)
                .orElse(resolved.policy().concurrencyLimit() instanceof ConsumerPolicy.AbsoluteLimit absolute
                    ? absolute.permits()
                    : -1);
            return this.limit > 0;
        } catch (ComputeShutdownException _) {
            this.rejected();
            return false;
        } catch (RuntimeException broken) {
            this.rejected();
            LOG.log(System.Logger.Level.WARNING, "could not register the chunk generation consumer", broken);
            return false;
        }
    }

    @Override
    public String toString() {
        return "RentedChunkExecutor[" + this.label
            + ", consumer=" + this.policy.consumerId()
            + ", limit=" + this.limit
            + ", inFlight=" + this.inFlight.get()
            + ", rented=" + this.rentedCount.sum()
            + ", fallback=" + this.fallbackCount.sum()
            + ", rejected=" + this.rejectedCount.sum()
            + ", halted=" + this.halted.get()
            + ']';
    }
}
