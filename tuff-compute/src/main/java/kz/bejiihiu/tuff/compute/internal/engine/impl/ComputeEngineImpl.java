package kz.bejiihiu.tuff.compute.internal.engine.impl;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeCancelledException;
import kz.bejiihiu.tuff.compute.ComputeConsumer;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeRejectedException;
import kz.bejiihiu.tuff.compute.ComputeRequest;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ComputeShutdownException;
import kz.bejiihiu.tuff.compute.ComputeTaskHandle;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.OverflowPolicy;
import kz.bejiihiu.tuff.compute.RegionRelief;
import kz.bejiihiu.tuff.compute.RegionReliefMetrics;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.compute.SchedulerMetrics;
import kz.bejiihiu.tuff.compute.internal.adaptive.AdaptiveConcurrencyController;
import kz.bejiihiu.tuff.compute.internal.adaptive.impl.AimdAdaptiveConcurrencyController;
import kz.bejiihiu.tuff.compute.internal.engine.ComputeEngine;
import kz.bejiihiu.tuff.compute.internal.metrics.JfrRecorder;
import kz.bejiihiu.tuff.compute.internal.metrics.MetricsCollector;
import kz.bejiihiu.tuff.compute.internal.metrics.impl.ComputeMetricsCollector;
import kz.bejiihiu.tuff.compute.internal.metrics.impl.CpuUtilizationProbe;
import kz.bejiihiu.tuff.compute.internal.metrics.impl.FlightJfrRecorder;
import kz.bejiihiu.tuff.compute.internal.metrics.impl.LatencyStats;
import kz.bejiihiu.tuff.compute.internal.metrics.impl.RecentTaskRing;
import kz.bejiihiu.tuff.compute.internal.metrics.impl.SchedulerMetricsSnapshot;
import kz.bejiihiu.tuff.compute.internal.queue.ComputeQueue;
import kz.bejiihiu.tuff.compute.internal.queue.LaneAwareQueue;
import kz.bejiihiu.tuff.compute.internal.queue.QueueEntry;
import kz.bejiihiu.tuff.compute.internal.queue.QuotaController;
import kz.bejiihiu.tuff.compute.internal.queue.impl.AtomicQuotaController;
import kz.bejiihiu.tuff.compute.internal.queue.impl.BoundedComputeQueue;
import kz.bejiihiu.tuff.compute.internal.relief.impl.RegionReliefImpl;
import kz.bejiihiu.tuff.compute.internal.spi.ComputeAdmissionPort;
import kz.bejiihiu.tuff.compute.internal.spi.ComputeBudgetPort;
import kz.bejiihiu.tuff.compute.internal.spi.ComputeThreadFactoryPort;
import kz.bejiihiu.tuff.compute.internal.util.ComputeClock;
import kz.bejiihiu.tuff.compute.internal.util.Durations;
import kz.bejiihiu.tuff.compute.internal.util.Preconditions;
import kz.bejiihiu.tuff.compute.internal.worker.impl.DynamicWorkerPool;
import org.jspecify.annotations.Nullable;

/**
 * The engine: lifecycle, submission validation, handle ownership and the housekeeping wiring.
 *
 * <p>The class is the only place that knows every component. It creates the queue and the quota
 * controller eagerly (they are thread free and may be used by a {@code NEW} scheduler for consumer
 * registration), and it defers everything that owns a thread to {@link #start()}:
 *
 * <ul>
 *     <li>metrics collector (it starts its own sampler thread in its constructor),</li>
 *     <li>worker pool,</li>
 *     <li>queue janitor,</li>
 *     <li>adaptive evaluation timer.</li>
 * </ul>
 *
 * <p>That is what makes "a {@code NEW} engine has no threads" true even with metrics enabled, and
 * what makes "a {@code TERMINATED} engine has no threads" checkable by thread name.
 *
 * <p>Terminal ownership invariants:
 * <ul>
 *     <li>only {@link TaskHandle} transitions a task into a terminal state and completes its
 *     future;</li>
 *     <li>only the worker that received an entry from {@link DispatcherImpl#next(int)} releases that
 *     entry's consumer quota slot;</li>
 *     <li>a queued entry never held a slot, so cancellation, expiry, eviction, consumer removal and
 *     shutdown never release one;</li>
 *     <li>exactly one metrics terminal event per accepted task: the caller that won the handle's
 *     terminal compare and set emits it.</li>
 * </ul>
 */
final class ComputeEngineImpl implements ComputeEngine, TaskHandle.Owner {

    private static final System.Logger LOG = System.getLogger(ComputeEngineImpl.class.getName());

    /**
     * Janitor tick. Kept small so queue expiry is real even without adaptive concurrency; the gauge
     * sampling cadence is the configured metrics sample interval, not this value.
     */
    private static final long JANITOR_TICK_MILLIS = 100L;

    /**
     * Extra time granted on top of the configured grace period for housekeeping to stop. Bounded on
     * purpose: shutdown must reach {@code TERMINATED} even when a component is wedged.
     */
    private static final long SHUTDOWN_SLACK_NANOS = TimeUnit.SECONDS.toNanos(2L);

    /**
     * Upper bound for stopping the janitor thread.
     */
    private static final Duration JANITOR_STOP_TIMEOUT = Duration.ofSeconds(2L);

    /**
     * Priority levels the platform pool may take. LOW always belongs to the virtual lane, so platform
     * sizing and the adaptive signals are never driven by work the pool cannot run. Bit {@code 0} is
     * {@link ComputePriority#LOW}, hence the mask starts at {@code 1110}.
     */
    private static final int PLATFORM_LEVEL_MASK = 0b1110;

    private final ComputeSettings settings;
    private final ComputeClock clock;

    /**
     * Relief configuration. Kept outside {@link ComputeSettings} on purpose: it is a separate numeric
     * budget (in-flight cap, core reserve) and a plain compute embedder must not have to know about it.
     */
    private final RegionReliefSettings reliefSettings;

    /**
     * {@code true} while the first worker spawn is deferred until the first processor budget arrives.
     *
     * <p>The server starts the engine before the region scheduler exists and can only compute the real
     * budget afterwards. Spawning from the provisional budget would create a pool that is immediately
     * shrunk, and the peak gauge would report a size the server never needed. Every sizing path reads
     * this flag, so a submission or the janitor cannot create workers before the budget is known.
     */
    private volatile boolean workersDeferred;

    /**
     * Region relief path of this engine. Created eagerly because it owns no thread; it only submits
     * through {@link #enqueue(ComputeRequest)}.
     */
    private final RegionReliefImpl relief;

    /**
     * Where every thread of the engine comes from. The legacy port delegates to the same factories
     * the engine used before this field existed, so a scheduler without a manager is unchanged.
     */
    private final ComputeThreadFactoryPort threads;

    /**
     * Platform admission cap every started task must hold while it runs. The thread layer installs a
     * controller backed port; without one the engine's own concurrency gate is the only limit.
     */
    private final ComputeAdmissionPort admission;

    /**
     * Processors the engine may use. The platform budget (not the raw core count) is applied here;
     * {@link #applyProcessorBudget(int)} updates it at runtime.
     */
    private volatile int processorBudget;

    /**
     * Hard ceiling of the pool for the current processor budget. Not frozen at construction: an
     * automatically sized pool resolves its ceiling from the budget every time the budget changes
     * ({@code maxThreads == -1} means "as many as the budget allows"), while an explicit
     * {@code maxThreads} stays the ceiling and is only clamped by the budget.
     */
    private volatile int workerCeiling;

    /**
     * Serializes every writer of the pool size: adaptive decisions (queue pressure and congestion),
     * processor budget changes and the shutdown that freezes both. The pool size, its concurrency
     * gate and the quota controller's total limit are moved together inside this lock, so a limit can
     * never be left behind on either side of a resize.
     *
     * <p>The stop of the pool is a write of the same state, which is why it takes this lock too,
     * instead of relying on the pool noticing a shutdown flag halfway through a resize. There is
     * exactly one writer at any moment: the adaptive decision owner either writes here or never runs.
     */
    private final Object sizingLock = new Object();

    /**
     * Set under {@link #sizingLock} right before the pool is stopped. Every later writer is a no-op,
     * so a resize can never race the stop or resurrect a pool that is going down. Volatile because
     * the adaptive path reads it before it takes the lock, to skip a decision it could not apply.
     */
    private volatile boolean sizingFrozen;

    private final ComputeQueue queue;
    private final QuotaController quota;

    private final ConsumerRegistryImpl registry = new ConsumerRegistryImpl();
    private final Map<Long, TaskHandle<?>> handles = new ConcurrentHashMap<>();
    private final RecentTaskRing recentTasks = new RecentTaskRing();
    private final Set<String> unregisteredConsumers = ConcurrentHashMap.newKeySet();

    private final AtomicLong taskIds = new AtomicLong();
    private final AtomicLong sequences = new AtomicLong();
    private final AtomicInteger appliedLimit = new AtomicInteger();

    private final Object lifecycleLock = new Object();
    private final AtomicReference<AsyncComputeScheduler.SchedulerState> state =
        new AtomicReference<>(AsyncComputeScheduler.SchedulerState.NEW);
    private final CountDownLatch terminated = new CountDownLatch(1);

    private volatile @Nullable MetricsCollector metricsCollector;
    private volatile @Nullable DispatcherImpl dispatcher;
    private volatile @Nullable DynamicWorkerPool pool;
    private volatile @Nullable VirtualLane virtualLane;
    private volatile @Nullable QueueJanitor janitor;
    private volatile @Nullable AdaptiveConcurrencyController adaptive;
    private volatile @Nullable ScheduledExecutorService adaptiveTimer;
    private volatile @Nullable ExecutorService completionExecutor;
    private volatile @Nullable Thread shutdownThread;

    /**
     * Creates an engine. No thread is created by this constructor.
     *
     * @param settings scheduler configuration
     * @param clock    clock used by every component
     */
    ComputeEngineImpl(final ComputeSettings settings, final ComputeClock clock) {
        this(settings, clock, ComputeBudgetPort.legacy(), ComputeThreadFactoryPort.legacy());
    }

    /**
     * Creates an engine with an explicit processor budget.
     *
     * <p>The value is a budget, not the raw core count: the platform already subtracted its region
     * tick threads, chunk workers, IO threads and headroom. Tests use this overload to make worker
     * sizing and adaptive bounds deterministic; the server passes the resolved budget (or the JVM
     * processor count before the real budget is known, then calls
     * {@link #applyProcessorBudget(int)}).
     *
     * @param settings        scheduler configuration
     * @param clock           clock used by every component
     * @param processorBudget processors available to the engine, at least {@code 1}
     */
    ComputeEngineImpl(final ComputeSettings settings, final ComputeClock clock, final int processorBudget) {
        this(settings, clock, processorBudget, ComputeThreadFactoryPort.legacy());
    }

    /**
     * Creates an engine whose budget comes from a port instead of a number.
     *
     * <p>The port is asked exactly once, here. It owns the arithmetic behind the number (including
     * any reserve subtraction), so the engine never re-applies it. Runtime updates still go through
     * {@link #applyProcessorBudget(int)} with a number the caller got from the same port.
     *
     * @param settings scheduler configuration
     * @param clock    clock used by every component
     * @param budget   source of the initial processor budget
     * @param threads  source of every engine thread
     * @throws NullPointerException     if an argument is {@code null}
     * @throws IllegalArgumentException if the port reports a processor count below {@code 1}
     */
    ComputeEngineImpl(
        final ComputeSettings settings,
        final ComputeClock clock,
        final ComputeBudgetPort budget,
        final ComputeThreadFactoryPort threads
    ) {
        this(settings, clock, budgetOf(budget), threads);
    }

    /**
     * Creates an engine with an explicit budget and an explicit thread port.
     *
     * @param settings        scheduler configuration
     * @param clock           clock used by every component
     * @param processorBudget processors available to the engine, at least {@code 1}
     * @param threads         source of every engine thread
     * @throws NullPointerException     if an argument is {@code null}
     * @throws IllegalArgumentException if {@code processorBudget} is not positive
     */
    ComputeEngineImpl(
        final ComputeSettings settings,
        final ComputeClock clock,
        final int processorBudget,
        final ComputeThreadFactoryPort threads
    ) {
        this(settings, clock, processorBudget, threads, RegionReliefSettings.defaults(), false);
    }

    /**
     * Creates an engine with relief settings and an optional deferred worker start.
     *
     * <p>A deferred start leaves the pool without workers until the first
     * {@link #applyProcessorBudget(int)} call. It exists for a server that starts the engine before it
     * knows how many cores it owns; an embedder that knows the budget at construction must not use it.
     *
     * @param settings         scheduler configuration
     * @param clock            clock used by every component
     * @param processorBudget  processors available to the engine, at least {@code 1}
     * @param threads          source of every engine thread
     * @param reliefSettings   region relief configuration
     * @param deferWorkerSpawn whether the first worker spawn waits for the first processor budget
     * @throws NullPointerException     if an argument is {@code null}
     * @throws IllegalArgumentException if {@code processorBudget} is not positive
     */
    ComputeEngineImpl(
        final ComputeSettings settings,
        final ComputeClock clock,
        final int processorBudget,
        final ComputeThreadFactoryPort threads,
        final RegionReliefSettings reliefSettings,
        final boolean deferWorkerSpawn
    ) {
        this(settings, clock, processorBudget, threads, reliefSettings, deferWorkerSpawn,
            ComputeAdmissionPort.unlimited());
    }

    /**
     * Creates an engine with relief settings, an optional deferred worker start and a platform
     * admission cap.
     *
     * <p>The admission port is the one outside authority over how many tasks may run at the whole
     * server level. A server installs the thread layer's controller here; an embedder passes
     * {@link ComputeAdmissionPort#unlimited()} and the engine's own gate stays the only limit.
     *
     * @param settings         scheduler configuration
     * @param clock            clock used by every component
     * @param processorBudget  processors available to the engine, at least {@code 1}
     * @param threads          source of every engine thread
     * @param reliefSettings   region relief configuration
     * @param deferWorkerSpawn whether the first worker spawn waits for the first processor budget
     * @param admission        platform admission cap every started task must hold
     * @throws NullPointerException     if an argument is {@code null}
     * @throws IllegalArgumentException if {@code processorBudget} is not positive
     */
    ComputeEngineImpl(
        final ComputeSettings settings,
        final ComputeClock clock,
        final int processorBudget,
        final ComputeThreadFactoryPort threads,
        final RegionReliefSettings reliefSettings,
        final boolean deferWorkerSpawn,
        final ComputeAdmissionPort admission
    ) {
        this.settings = Preconditions.requireNonNull(settings, "settings");
        this.clock = Preconditions.requireNonNull(clock, "clock");
        this.threads = Preconditions.requireNonNull(threads, "threads");
        this.admission = Preconditions.requireNonNull(admission, "admission");
        this.reliefSettings = Preconditions.requireNonNull(reliefSettings, "reliefSettings");
        Preconditions.checkAtLeast(processorBudget, 1, "processorBudget");
        this.processorBudget = processorBudget;
        this.workerCeiling = this.ceilingFor(processorBudget);
        this.workersDeferred = deferWorkerSpawn;
        final int initialConcurrency = Math.max(1, settings.workers().resolveThreadCount(processorBudget));
        this.queue = new BoundedComputeQueue(settings, clock);
        this.quota = new AtomicQuotaController(initialConcurrency);
        this.queue.setEvictionListener(this::onEvicted);
        this.relief = new RegionReliefImpl(this, reliefSettings, clock);
    }

    /**
     * Reads the budget from the port, failing on a missing port with the usual null message.
     *
     * @param budget port to ask
     * @return the processor budget
     */
    private static int budgetOf(final ComputeBudgetPort budget) {
        return Preconditions.requireNonNull(budget, "budget").processors();
    }

    @Override
    public void start() {
        synchronized (this.lifecycleLock) {
            final AsyncComputeScheduler.SchedulerState current = this.state.get();
            if (current == AsyncComputeScheduler.SchedulerState.TERMINATED) {
                throw new ComputeShutdownException("compute scheduler is terminated and cannot be restarted");
            }
            if (current != AsyncComputeScheduler.SchedulerState.NEW) {
                return;
            }
            try {
                this.registerConfiguredConsumers();
                this.wireRuntime();
                // publish RUNNING only after the whole runtime exists, so a concurrent submission
                // can never observe a running scheduler with a half built metrics collector
                this.state.set(AsyncComputeScheduler.SchedulerState.RUNNING);
                this.startRuntime();
            } catch (RuntimeException | Error failure) {
                this.abortStart();
                throw failure;
            }
        }
    }

    @Override
    public void shutdown(final Duration gracePeriod) {
        Preconditions.requireNonNull(gracePeriod, "gracePeriod");
        Preconditions.checkNonNegative(Durations.toNanosSaturated(gracePeriod), "gracePeriod");
        this.beginShutdown(false, gracePeriod);
    }

    @Override
    public void shutdownNow() {
        this.beginShutdown(true, Duration.ZERO);
    }

    @Override
    public boolean awaitTermination(final Duration timeout) throws InterruptedException {
        Preconditions.requireNonNull(timeout, "timeout");
        Preconditions.checkNonNegative(Durations.toNanosSaturated(timeout), "timeout");
        final long timeoutNanos = Durations.toNanosSaturated(timeout);
        final boolean inTime = this.terminated.await(timeoutNanos, TimeUnit.NANOSECONDS);
        if (inTime) {
            final Thread thread = this.shutdownThread;
            if (thread != null && thread != Thread.currentThread()) {
                thread.join();
            }
        }
        return this.state.get() == AsyncComputeScheduler.SchedulerState.TERMINATED;
    }

    @Override
    public AsyncComputeScheduler.SchedulerState state() {
        return this.state.get();
    }

    @Override
    public <T> ComputeTaskHandle<T> enqueue(final ComputeRequest<T> request) {
        Preconditions.requireNonNull(request, "request");
        final AsyncComputeScheduler.SchedulerState current = this.state.get();
        if (current != AsyncComputeScheduler.SchedulerState.RUNNING) {
            throw new ComputeShutdownException("compute scheduler is not running (state=" + current + ')');
        }
        final ComputeConsumer consumer = this.resolveConsumer(request.consumerId());
        if (!consumer.allowedTaskTypes().contains(request.taskType())) {
            throw this.reject(request.consumerId(), request.priority(), ComputeRejectedException.Reason.TASK_TYPE_NOT_ALLOWED,
                "consumer " + consumer.id() + " does not allow task type " + request.taskType());
        }
        if (request.priority().outranks(consumer.maxPriority())) {
            throw this.reject(request.consumerId(), request.priority(), ComputeRejectedException.Reason.PRIORITY_NOT_ALLOWED,
                "consumer " + consumer.id() + " may not submit priority " + request.priority());
        }
        return this.accept(consumer.id(), request);
    }

    @Override
    public ComputeConsumer registerConsumer(final ComputeConsumer consumer) {
        Preconditions.requireNonNull(consumer, "consumer");
        if (this.state.get() == AsyncComputeScheduler.SchedulerState.TERMINATED) {
            throw new ComputeShutdownException("compute scheduler is terminated");
        }
        this.unregisteredConsumers.remove(consumer.id());
        // register the queue stream and the quota before the registry becomes visible: a submission
        // that resolves the consumer from the registry must find a stream to offer into
        this.queue.registerConsumer(consumer.id(), consumer.policy());
        this.quota.updateConsumerPolicy(consumer.id(), consumer.policy());
        final ComputeConsumer stored = this.registry.register(consumer);
        final MetricsCollector collector = this.metricsCollector;
        if (collector != null) {
            collector.onConsumerRegistered(stored, this.quota.limit(stored.id()));
        }
        return stored;
    }

    @Override
    public boolean unregisterConsumer(final String consumerId) {
        Preconditions.requireNonBlank(consumerId, "consumerId");
        final Optional<ComputeConsumer> removed = this.registry.unregister(consumerId);
        if (removed.isEmpty()) {
            return false;
        }
        // queued work has not started, so it can still be cancelled; work that is already running is
        // deliberately left alone and completes with its result (workers are never interrupted)
        for (final QueueEntry entry : this.queue.unregisterConsumer(consumerId)) {
            this.cancelQueued(entry, ComputeCancelledException.Reason.CONSUMER_UNREGISTERED);
        }
        final DispatcherImpl currentDispatcher = this.dispatcher;
        if (currentDispatcher != null) {
            currentDispatcher.cancelCarriedConsumer(consumerId, ComputeCancelledException.Reason.CONSUMER_UNREGISTERED);
        }
        this.unregisteredConsumers.add(consumerId);
        this.removeQuotaIfIdle(consumerId);
        final MetricsCollector collector = this.metricsCollector;
        if (collector != null) {
            collector.onConsumerUnregistered(consumerId);
        }
        return true;
    }

    @Override
    public void updateConsumerPolicy(final String consumerId, final ConsumerPolicy policy) {
        Preconditions.requireNonBlank(consumerId, "consumerId");
        Preconditions.requireNonNull(policy, "policy");
        final ComputeConsumer updated = this.registry.updatePolicy(consumerId, policy);
        this.queue.updatePolicy(consumerId, policy);
        this.quota.updateConsumerPolicy(consumerId, policy);
        final MetricsCollector collector = this.metricsCollector;
        if (collector != null) {
            collector.onConsumerPolicyUpdated(updated, this.quota.limit(consumerId));
        }
    }

    @Override
    public Optional<ComputeConsumer> consumer(final String consumerId) {
        return this.registry.find(consumerId);
    }

    @Override
    public Set<String> consumerIds() {
        return this.registry.ids();
    }

    @Override
    public SchedulerMetrics metrics() {
        final MetricsCollector collector = this.metricsCollector;
        if (collector != null) {
            return collector.schedulerMetrics();
        }
        return this.emptyMetrics();
    }

    @Override
    public ComputeSettings settings() {
        return this.settings;
    }

    @Override
    public ComputeClock clock() {
        return this.clock;
    }

    @Override
    public RegionRelief regionRelief() {
        return this.relief;
    }

    /**
     * Returns the relief counters in the shape the metrics snapshot carries.
     *
     * @return the relief snapshot, never {@code null}
     */
    RegionReliefMetrics reliefMetrics() {
        return this.relief.metrics();
    }

    @Override
    public boolean setPriority(final TaskHandle<?> handle, final ComputePriority priority) {
        final QueueEntry entry = handle.entry();
        if (entry == null) {
            return false;
        }
        final QueueEntry moved = this.queue.reprioritise(entry, priority);
        if (moved == null) {
            // claimed by a worker, already terminal, or a late sibling move won: the task keeps the
            // level it is actually queued or running at, which is what the caller is told
            return false;
        }
        handle.reprioritised(moved, priority);
        return true;
    }

    @Override
    public boolean requestCancel(final TaskHandle<?> handle) {
        final QueueEntry entry = handle.entry();
        if (entry == null) {
            return false;
        }
        if (this.queue.remove(entry)) {
            this.cancelQueued(entry, handle.cancelReason());
            return true;
        }
        final DispatcherImpl currentDispatcher = this.dispatcher;
        if (currentDispatcher != null && currentDispatcher.removeCarried(entry)) {
            this.cancelQueued(entry, handle.cancelReason());
            return true;
        }
        final ComputeTaskHandle.State taskState = handle.state();
        // a claimed entry is owned by a worker; the flag makes it terminalize itself on that thread.
        // QUEUED here means the poll is in flight, which the same worker path covers.
        return taskState == ComputeTaskHandle.State.RUNNING || taskState == ComputeTaskHandle.State.QUEUED;
    }

    @Override
    public void onTerminal(final TaskHandle<?> handle) {
        this.handles.remove(handle.taskId());
        // one terminal event per task, so this is the single writer of the ring; no locks and no
        // allocations, the strings are the ones the handle already owns
        this.recentTasks.record(
            handle.taskId(),
            handle.consumerId(),
            handle.taskType(),
            handle.priority(),
            handle.laneName(),
            handle.rawLabel(),
            handle.executionNanos(),
            handle.queueWaitNanos(),
            handle.state()
        );
        this.removeQuotaIfIdle(handle.consumerId());
    }

    @Override
    public String toString() {
        final DynamicWorkerPool currentPool = this.pool;
        final MetricsCollector collector = this.metricsCollector;
        final String workers = currentPool == null
            ? "none"
            : currentPool.workerCount() + "/" + currentPool.desiredWorkers() + " live/desired, limit "
                + currentPool.concurrencyLimit();
        final VirtualLane lane = this.virtualLane;
        final SchedulerMetrics.VirtualLane laneMetrics = lane == null ? null : lane.snapshot().virtual();
        final String virtual = laneMetrics == null
            ? "not started"
            : laneMetrics.running() + "/" + laneMetrics.limit();
        return "AsyncComputeScheduler[state=" + this.state.get()
            + ", workers=" + workers
            + ", virtual=" + virtual
            + ", queued=" + this.queue.size() + '/' + this.queue.capacity()
            + ", consumers=" + this.registry.size()
            + ", metrics=" + (collector != null) + ']';
    }

    /**
     * Runs one janitor sweep immediately.
     *
     * <p>Diagnostics and deterministic tests use it to avoid waiting for the tick.
     */
    void sweepNow() {
        final QueueJanitor current = this.janitor;
        if (current != null) {
            current.sweepNow();
        }
    }

    /**
     * Runs one janitor tick and one gauge sample immediately.
     */
    void sampleNow() {
        final QueueJanitor current = this.janitor;
        if (current != null) {
            current.sampleNow();
        }
    }

    /**
     * Returns the adaptive controller.
     *
     * <p>The engine always creates one; it is {@code null} only before {@link #start()} wired the
     * runtime.
     *
     * @return the controller of this engine
     */
    @Nullable AdaptiveConcurrencyController adaptiveController() {
        return this.adaptive;
    }

    /**
     * Returns the virtual lane.
     *
     * <p>The lane always exists at runtime; it is {@code null} only before {@link #start()} wired it,
     * because it needs the dispatcher and the pool.
     *
     * <p>Diagnostics and leak tests use it to inspect the lane's own thread bookkeeping.
     *
     * @return the lane of this engine
     */
    @Nullable VirtualLane virtualLane() {
        return this.virtualLane;
    }

    /**
     * Evaluates the adaptive controller once and applies the result.
     *
     * <p>The timer calls this every decision window; tests call it directly with a manual clock.
     */
    void evaluateAdaptiveNow() {
        final AdaptiveConcurrencyController controller = this.adaptive;
        final DynamicWorkerPool currentPool = this.pool;
        if (controller == null || currentPool == null || this.workersDeferred || this.sizingFrozen) {
            return;
        }
        final int requested = controller.evaluate();
        // the ceiling is the budget minus the headroom unit, so growing into it cannot spend the unit
        // reliefBudgetFloor reserves for the relief path. resolveThreadCount counts the same unit, which
        // is why an automatic pool starts exactly on this ceiling and only moves when the budget moves.
        final int limit = Math.min(requested, this.ceilingFor(this.processorBudget));
        if (limit == this.appliedLimit.get()) {
            return;
        }
        this.applyPoolSize(limit);
    }

    @Override
    public void applyProcessorBudget(final int processors) {
        Preconditions.checkPositive(processors, "processors");
        final DynamicWorkerPool currentPool = this.pool;
        if (currentPool == null
            || this.state.get() != AsyncComputeScheduler.SchedulerState.RUNNING
            || !this.settings.workers().automaticThreadCount()) {
            // fixed pool or not running: documented no-op, the budget cannot change anything
            return;
        }
        final int previousBudget = this.processorBudget;
        final int previousCeiling = this.workerCeiling;
        final int ceiling = this.ceilingFor(processors);
        final int target = this.settings.workers().resolveThreadCount(processors);
        this.processorBudget = processors;
        synchronized (this.sizingLock) {
            this.workerCeiling = ceiling;
            // the pool's hard ceiling moves first: a resize can only grow into indices the pool and
            // the dispatcher already made room for
            currentPool.setCeiling(ceiling);
        }
        if (this.workersDeferred) {
            // the first real budget is what the pool was waiting for: spawn it once, at this size, so
            // no transient worker count is ever recorded
            this.releaseDeferredWorkers(target);
            LOG.log(System.Logger.Level.INFO,
                "compute pool created with " + target + " worker(s) for the processor budget of "
                    + processors + " (ceiling " + previousCeiling + " -> " + ceiling + ')');
            return;
        }
        final AdaptiveConcurrencyController controller = this.adaptive;
        if (controller != null) {
            // the controller keeps its short-term throttle, but it must not outlive the budget
            controller.updateCeiling(ceiling);
            this.applyPoolSize(Math.min(this.appliedLimit.get(), target));
        }
        LOG.log(System.Logger.Level.INFO,
            "compute processor budget changed from " + previousBudget + " to " + processors
                + " (target workers " + target + ", ceiling " + previousCeiling + " -> " + ceiling + ')');
    }

    /**
     * Starts the deferred pool at its first real size.
     *
     * <p>Called once, under {@link #sizingLock}, by the first budget application. Clearing the flag
     * before the resize is what lets the resize spawn: every other sizing path refuses to run while
     * the flag is set.
     *
     * @param target workers the first budget resolves to, at least {@code 1}
     */
    private void releaseDeferredWorkers(final int target) {
        synchronized (this.sizingLock) {
            this.workersDeferred = false;
            this.applyPoolSize(target);
        }
    }

    /**
     * Returns the current desired worker count.
     *
     * <p>Diagnostics and tests use it; it is the value the pool is currently aiming for, before its
     * own keep-alive retirement.
     *
     * @return desired workers, or {@code 0} when the pool does not exist
     */
    int desiredWorkers() {
        final DynamicWorkerPool currentPool = this.pool;
        return currentPool == null ? 0 : currentPool.desiredWorkers();
    }

    /**
     * Returns the execution capacity the quota controller resolves relative limits against.
     *
     * <p>It is the platform pool size plus the virtual lane permits, not just the worker count:
     * blocking LOW work runs on the lane without holding a platform worker, so a share of the
     * platform pool alone would starve it. Absolute limits are not capped by this value.
     *
     * @return the current execution capacity, at least {@code 1}
     */
    int totalLimit() {
        return this.quota.totalLimit();
    }

    /**
     * Adds the virtual lane permits to the platform worker count.
     *
     * <p>The lane config is fixed for the life of the engine, so the only part that moves at runtime
     * is the platform size. Every writer of that size goes through
     * {@link #applyPoolSize(int)} or {@link #wireRuntime()}, and both feed the result back into
     * {@link QuotaController#updateTotalLimit(int)}, which is what keeps a relative consumer limit in
     * step with both lanes. The metrics collector resolves reported limits from the same
     * {@link QuotaController#totalLimit()}, so a resize cannot leave a stale limit behind in
     * {@code /tuff compute consumers} either.
     *
     * @param platformWorkers workers the platform pool may run at the same time, at least {@code 1}
     * @return platform workers plus the lane permits
     */
    private int executionCapacity(final int platformWorkers) {
        return platformWorkers + this.settings.lanes().virtual().maxConcurrent();
    }

    /**
     * Resolves the hard worker ceiling for a processor budget.
     *
     * <p>One rule, shared with {@link ComputeSettings.Workers#resolveThreadCount(int)} and with
     * {@code ComputeUtmiAdapter.reliefBudgetFloor}: an automatically sized pool keeps <b>one processor
     * of headroom</b>, so a budget of {@code N} never runs more than {@code N - 1} workers. That is what
     * makes the floor meaningful - the relief budget floor adds the same unit on top of
     * {@code min-threads + reserved-cores}, and this ceiling is what stops a later grow from spending it.
     *
     * <p>An explicit {@code maxThreads} is the ceiling and is only clamped by the budget, never widened
     * by it. A fixed {@code threads} count is not automatic sizing, so it keeps the budget as its
     * ceiling exactly as before. {@code min-threads} is always the floor, because a pool that cannot
     * reach its configured minimum would not be sized the way the administrator asked.
     *
     * @param budget processors available to the engine, at least {@code 1}
     * @return the hard worker ceiling for that budget
     */
    private int ceilingFor(final int budget) {
        final ComputeSettings.Workers workers = this.settings.workers();
        final int resolved;
        if (workers.maxThreads() != -1) {
            resolved = Math.min(workers.maxThreads(), budget);
        } else if (workers.automaticThreadCount()) {
            resolved = budget - 1;
        } else {
            resolved = budget;
        }
        return Math.max(1, Math.max(workers.minThreads(), resolved));
    }

    /**
     * Returns the worker floor the pool must keep alive.
     *
     * <p>{@code min-threads} plus the relief reserve: the relief path holds that many worker
     * equivalents for itself, and neither keep-alive retirement nor an adaptive shrink may take them
     * away. The pool caps the result at its own maximum, so a reserve that does not fit loses.
     *
     * @return the minimum workers to keep alive, at least {@code 1}
     */
    private int minimumWorkers() {
        return this.settings.workers().minThreads() + this.reliefSettings.effectiveReservedCores();
    }

    private void wireRuntime() {
        final JfrRecorder recorder = new FlightJfrRecorder();
        final ComputeSettings.Lanes.Virtual laneConfig = this.settings.lanes().virtual();
        final MetricsCollector collector = new ComputeMetricsCollector(
            this.settings,
            this.clock,
            recorder,
            this::laneSnapshot,
            this::runningTaskSnapshot,
            this.recentTasks::snapshot,
            this.quota::totalLimit,
            this.threads,
            () -> Optional.of(this.reliefMetrics())
        );
        this.metricsCollector = collector;
        final DispatcherImpl newDispatcher = new DispatcherImpl(
            this.queue,
            this.quota,
            this.admission,
            collector,
            this.registry,
            this.clock,
            this::isClaiming,
            this::recordAdaptiveSample,
            PLATFORM_LEVEL_MASK
        );
        this.dispatcher = newDispatcher;
        final EngineTaskRunner runner = new EngineTaskRunner(newDispatcher, collector, this.clock);
        final EngineWorkerLoop newLoop = new EngineWorkerLoop(newDispatcher, runner);
        final DynamicWorkerPool newPool = new DynamicWorkerPool(
            this.settings.workers(),
            this.settings.scheduling(),
            this.processorBudget,
            this.minimumWorkers(),
            newLoop,
            this.clock,
            this.threads.platform(this.settings.workers().threadNamePrefix(), true)
        );
        newLoop.bindPool(newPool);
        this.pool = newPool;
        // Future completions that would otherwise run on the janitor, the shutdown thread or a
        // submitting thread are dispatched here instead. One virtual thread per completion keeps a
        // blocking dependent stage from delaying any other completion or any scheduler thread.
        this.completionExecutor = Executors.newThreadPerTaskExecutor(
            this.threads.virtual(this.settings.workers().threadNamePrefix() + "-completion")
        );
        if (!(this.queue instanceof LaneAwareQueue laneQueue)) {
            throw new IllegalStateException("the virtual lane requires a lane aware queue, got " + this.queue.getClass());
        }
        this.virtualLane = new VirtualLane(
            laneConfig,
            laneQueue,
            newDispatcher,
            runner,
            newPool,
            this.clock,
            recorder,
            this.settings.metrics().jfrEnabled(),
            this::isClaiming,
            this.settings.workers().threadNamePrefix(),
            this.threads
        );
        this.quota.updateTotalLimit(this.executionCapacity(newPool.concurrencyLimit()));
        this.appliedLimit.set(newPool.concurrencyLimit());
        final AdaptiveConcurrencyController controller = new AimdAdaptiveConcurrencyController(
            this.settings,
            this.clock,
            newPool.concurrencyLimit(),
            this.processorBudget,
            newPool::activeWorkers,
            CpuUtilizationProbe::sample
        );
        // the engine owns the ceiling rule (budget minus the headroom unit); the controller only
        // mirrors it, so it must not keep the one it derived on its own from the raw budget
        controller.updateCeiling(this.workerCeiling);
        this.adaptive = controller;
        this.replayConsumers();
    }

    private SchedulerMetrics.LaneMetrics laneSnapshot() {
        final VirtualLane lane = this.virtualLane;
        return lane == null ? SchedulerMetrics.LaneMetrics.disabled() : lane.snapshot();
    }

    /**
     * Builds the running task view from the live handle map.
     *
     * <p>Called once per metrics snapshot, never from a worker or a submitting thread. The handle
     * map already holds every task that has not reached a terminal state, so filtering by state is
     * enough; elapsed time is measured against the snapshot instant.
     *
     * @return the running tasks, slowest first
     */
    private List<SchedulerMetrics.RunningTaskInfo> runningTaskSnapshot() {
        final long nowNanos = this.clock.nanoTime();
        final List<SchedulerMetrics.RunningTaskInfo> running = new ArrayList<>();
        for (final TaskHandle<?> handle : this.handles.values()) {
            if (handle.state() != ComputeTaskHandle.State.RUNNING) {
                continue;
            }
            final @Nullable String lane = handle.laneName();
            final @Nullable Instant startedAt = handle.startedAt();
            if (lane == null || startedAt == null) {
                // defensive: without published start bookkeeping the row would be a lie
                continue;
            }
            running.add(new SchedulerMetrics.RunningTaskInfo(
                handle.taskId(),
                handle.consumerId(),
                handle.taskType(),
                handle.priority(),
                lane,
                handle.label(),
                startedAt,
                Math.max(0L, nowNanos - handle.startedAtNanos())
            ));
        }
        running.sort((first, second) -> Long.compare(second.elapsedNanos(), first.elapsedNanos()));
        return List.copyOf(running);
    }

    private void startRuntime() {
        final DynamicWorkerPool newPool = this.pool;
        final DispatcherImpl newDispatcher = this.dispatcher;
        final MetricsCollector collector = this.metricsCollector;
        final AdaptiveConcurrencyController controller = this.adaptive;
        if (newPool == null || newDispatcher == null || collector == null || controller == null) {
            throw new IllegalStateException("compute runtime was not wired");
        }
        if (this.workersDeferred) {
            // the server knows the budget only after its region scheduler started, so the pool is
            // created empty and spawned by the first applyProcessorBudget call
            newPool.startDeferred();
        } else {
            newPool.start();
        }
        final VirtualLane lane = this.virtualLane;
        if (lane != null) {
            lane.start();
        }
        final QueueJanitor newJanitor = new QueueJanitor(
            this.queue,
            newDispatcher,
            collector,
            newPool,
            this.clock,
            controller,
            this::growthBacklog,
            this.janitorTickMillis(),
            Durations.toNanosSaturated(this.settings.metrics().sampleInterval())
        );
        this.janitor = newJanitor;
        final Thread janitorThread = this.threads.named(
            this.settings.workers().threadNamePrefix() + "-janitor",
            true
        ).newThread(newJanitor);
        janitorThread.setUncaughtExceptionHandler((thread, failure) ->
            LOG.log(System.Logger.Level.ERROR, "compute janitor died", failure));
        newJanitor.attach(janitorThread);
        janitorThread.start();
        newJanitor.sampleNow();
        this.startAdaptiveTimer(controller);
    }

    private void startAdaptiveTimer(final AdaptiveConcurrencyController controller) {
        controller.start();
        final long periodMillis = Math.max(1_000L, Durations.toMillisSaturated(controller.sampleWindow()));
        final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            this.threads.platform(this.settings.workers().threadNamePrefix() + "-adaptive", true)
        );
        timer.scheduleWithFixedDelay(this::evaluateAdaptiveSafely, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
        this.adaptiveTimer = timer;
    }

    private void evaluateAdaptiveSafely() {
        try {
            this.evaluateAdaptiveNow();
        } catch (Throwable failure) {
            LOG.log(System.Logger.Level.WARNING, "adaptive evaluation failed", failure);
        }
    }

    private long janitorTickMillis() {
        final long configured = Durations.toMillisSaturated(this.settings.metrics().sampleInterval());
        return Math.clamp(configured, 10L, JANITOR_TICK_MILLIS);
    }

    private void registerConfiguredConsumers() {
        final ComputeSettings.Consumers consumers = this.settings.consumers();
        this.registerIfAbsent(
            AsyncComputeScheduler.DEFAULT_CONSUMER_ID,
            this.inheritedPolicy(AsyncComputeScheduler.DEFAULT_CONSUMER_ID)
        );
        for (final Map.Entry<String, ConsumerPolicy> override : consumers.overrides().entrySet()) {
            if (!AsyncComputeScheduler.DEFAULT_CONSUMER_ID.equals(override.getKey())) {
                this.registerIfAbsent(override.getKey(), this.inheritedPolicy(override.getKey()));
            }
        }
        // relief is wired like any other consumer: an idle trigger reports zero windows, it never
        // makes the consumer vanish
        this.registerIfAbsent(RegionRelief.CONSUMER_ID, this.reliefPolicy());
    }

    /**
     * Returns the policy of the relief consumer.
     *
     * <p>An explicit {@code consumers.region-relief} section wins, because that is where an
     * administrator tunes every other consumer. Without it the dedicated relief policy applies, which
     * is bounded and expires quickly instead of inheriting the generic default.
     *
     * @return the policy the relief consumer is registered with
     */
    private ConsumerPolicy reliefPolicy() {
        final ConsumerPolicy explicit = this.settings.consumers().overrides().get(RegionRelief.CONSUMER_ID);
        return explicit != null ? explicit : this.reliefSettings.consumerPolicy();
    }

    /**
     * Returns the policy the scheduler uses when it registers a consumer itself.
     *
     * <p>An explicit {@code consumers.<id>} override wins. Otherwise the default policy is used, with
     * its overflow behaviour replaced by {@link ComputeSettings.QueueSettings#overflowPolicy()}: that
     * key is the default for the built-in default consumer and for dynamic registrations, so a
     * globally configured REJECT/DROP_OLDEST actually has an effect.
     *
     * @param consumerId consumer that is about to be registered
     * @return the inherited policy
     */
    private ConsumerPolicy inheritedPolicy(final String consumerId) {
        final ConsumerPolicy explicit = this.settings.consumers().overrides().get(consumerId);
        if (explicit != null) {
            return explicit;
        }
        final ConsumerPolicy base = this.settings.consumers().defaultPolicy();
        final OverflowPolicy queueOverflow = this.settings.queue().overflowPolicy();
        if (base.overflowPolicy() == queueOverflow) {
            return base;
        }
        return new ConsumerPolicy(
            base.concurrencyLimit(),
            base.maxQueuedTasks(),
            base.fairShareWeight(),
            queueOverflow,
            base.maxQueueWait()
        );
    }

    private void registerIfAbsent(final String consumerId, final ConsumerPolicy policy) {
        if (this.registry.find(consumerId).isPresent()) {
            return;
        }
        final ComputeConsumer consumer = RegionRelief.CONSUMER_ID.equals(consumerId)
            // relief is a deferrable NORMAL path by contract: no HIGH, no CRITICAL, and only the
            // task types it actually uses
            ? ComputeConsumer.of(
                consumerId,
                Set.of(ComputeTaskType.GENERAL, ComputeTaskType.CUSTOM),
                ComputePriority.NORMAL,
                policy
            )
            : ComputeConsumer.of(consumerId, policy);
        this.registry.register(consumer);
        this.queue.registerConsumer(consumerId, policy);
        this.quota.updateConsumerPolicy(consumerId, policy);
    }

    private void replayConsumers() {
        final MetricsCollector collector = this.metricsCollector;
        if (collector == null) {
            return;
        }
        for (final ComputeConsumer consumer : this.registry.all()) {
            collector.onConsumerRegistered(consumer, this.quota.limit(consumer.id()));
        }
    }

    private ComputeConsumer resolveConsumer(final String consumerId) {
        final Optional<ComputeConsumer> existing = this.registry.find(consumerId);
        if (existing.isPresent()) {
            return existing.get();
        }
        if (!this.settings.consumers().allowDynamicRegistration()) {
            throw this.reject(consumerId, ComputePriority.defaultPriority(),
                ComputeRejectedException.Reason.CONSUMER_UNKNOWN,
                "consumer " + consumerId + " is not registered and dynamic registration is disabled");
        }
        return this.registerConsumer(ComputeConsumer.of(consumerId, this.inheritedPolicy(consumerId)));
    }

    private <T> ComputeTaskHandle<T> accept(final String consumerId, final ComputeRequest<T> request) {
        final long taskId = this.taskIds.incrementAndGet();
        final long sequence = this.sequences.incrementAndGet();
        final long submittedAtNanos = this.clock.nanoTime();
        final ExecutorService completions = this.completionExecutor;
        final TaskHandle<T> handle = new TaskHandle<>(
            taskId,
            consumerId,
            request.taskType(),
            request.priority(),
            this.clock.instant(),
            submittedAtNanos,
            request.label(),
            this,
            completions == null ? Runnable::run : completions
        );
        final QueueEntry entry = new QueueEntry(
            taskId,
            consumerId,
            request.taskType(),
            request.priority(),
            sequence,
            submittedAtNanos,
            request.task(),
            handle
        );
        handle.bindEntry(entry);
        this.handles.put(taskId, handle);
        final MetricsCollector collector = this.metricsCollector;
        if (collector != null) {
            // publish the submission before the entry can be claimed, so a worker can never record a
            // completion before its submission and drive the derived depth negative
            collector.onSubmitted(entry);
        }
        final ComputeQueue.OfferResult result = this.queue.offerRegistered(entry);
        return switch (result) {
            case ACCEPTED -> {
                final VirtualLane lane = this.virtualLane;
                if (lane != null) {
                    lane.onSubmission(request.priority());
                }
                final DynamicWorkerPool currentPool = this.pool;
                if (currentPool != null) {
                    // an idle worker may be parked for idle-wait; a submission is the signal it is
                    // waiting for
                    currentPool.wakeUp();
                }
                yield handle;
            }
            case CLOSED -> {
                this.withdraw(collector, entry);
                this.handles.remove(taskId);
                handle.reject();
                throw new ComputeShutdownException("compute scheduler stopped accepting work during submission");
            }
            case CONSUMER_UNKNOWN -> {
                this.withdraw(collector, entry);
                this.handles.remove(taskId);
                handle.reject();
                throw this.reject(consumerId, request.priority(), ComputeRejectedException.Reason.CONSUMER_UNKNOWN,
                    "consumer " + consumerId + " was unregistered while the task was being submitted");
            }
            case QUEUE_FULL -> {
                this.withdraw(collector, entry);
                this.handles.remove(taskId);
                handle.reject();
                throw this.reject(consumerId, request.priority(), ComputeRejectedException.Reason.QUEUE_FULL,
                    "global queue capacity " + this.queue.capacity() + " is exhausted");
            }
            case CONSUMER_QUEUE_FULL -> {
                this.withdraw(collector, entry);
                this.handles.remove(taskId);
                handle.reject();
                throw this.reject(consumerId, request.priority(), ComputeRejectedException.Reason.CONSUMER_QUEUE_FULL,
                    "consumer " + consumerId + " reached its queue bound");
            }
        };
    }

    /**
     * Takes back a submission counter that was published before a refused offer.
     *
     * @param collector collector to notify, or {@code null} when metrics are off
     * @param entry     entry that never reached the queue
     */
    private void withdraw(final @Nullable MetricsCollector collector, final QueueEntry entry) {
        if (collector != null) {
            collector.onSubmissionWithdrawn(entry);
        }
    }

    private ComputeRejectedException reject(
        final String consumerId,
        final ComputePriority priority,
        final ComputeRejectedException.Reason reason,
        final String message
    ) {
        final MetricsCollector collector = this.metricsCollector;
        if (collector != null) {
            collector.onRejected(consumerId, reason);
        }
        return new ComputeRejectedException(reason, consumerId, priority, message);
    }

    /**
     * Moves the pool, its concurrency gate and the quota limit together.
     *
     * <p>Every writer of the pool size goes through here, which is what keeps the three numbers from
     * drifting apart: a pool that grew without its gate and quota would run fewer bodies than it has
     * workers, and a gate above the worker count would admit work no worker can pick up, so the queue
     * would grow for no reason.
     *
     * @param target requested worker count; the pool clamps it into its own min/max window
     */
    private void applyPoolSize(final int target) {
        final DynamicWorkerPool currentPool = this.pool;
        if (currentPool == null || this.workersDeferred) {
            return;
        }
        synchronized (this.sizingLock) {
            if (this.sizingFrozen) {
                // the pool is going down; a size chosen a moment ago must not reopen it
                return;
            }
            currentPool.resize(target);
            // the pool owns the min/max clamp, so the limit follows the applied size, not the request
            final int applied = currentPool.desiredWorkers();
            final AdaptiveConcurrencyController controller = this.adaptive;
            if (controller != null && controller.currentLimit() != applied) {
                // the request was clamped (worker floor, processor budget, pool ceiling): tell the
                // controller what is really running, or it would repeat the same request every window
                controller.syncAppliedLimit(applied);
            }
            currentPool.setConcurrencyLimit(applied);
            // the quota resolves relative limits against the total execution capacity, so the
            // virtual lane permits are part of the number too
            this.quota.updateTotalLimit(this.executionCapacity(currentPool.concurrencyLimit()));
            this.appliedLimit.set(applied);
        }
    }

    private void recordAdaptiveSample(final long queueWaitNanos, final long executionNanos, final boolean failed) {
        final AdaptiveConcurrencyController controller = this.adaptive;
        if (controller != null) {
            controller.recordSample(queueWaitNanos, executionNanos, failed);
        }
    }

    /**
     * Returns the queue depth the platform pool can actually act on.
     *
     * <p>LOW work belongs to the virtual lane, so it must not make the platform pool grow or count as
     * backlog in the adaptive signal.
     *
     * @return queued entries eligible for the platform lane
     */
    int platformBacklog() {
        if (this.queue instanceof LaneAwareQueue aware) {
            return aware.queuedInLane(LaneAwareQueue.Lane.PLATFORM, PLATFORM_LEVEL_MASK);
        }
        return this.queue.size();
    }

    /**
     * Returns the platform backlog that feeds the adaptive controller.
     *
     * <p>Region relief work is excluded on purpose: relief exists to make an overloaded region
     * cheaper, not to justify a bigger compute pool. Counting it would let a lagging region grow the
     * pool with work it is only trying to shed, which is the opposite of the intent. The work is still
     * queued, still admitted and still visible in the queue gauges.
     *
     * @return queued platform entries except region relief work
     */
    int growthBacklog() {
        return Math.max(0, this.platformBacklog() - this.queue.size(RegionRelief.CONSUMER_ID));
    }

    private boolean isClaiming() {
        return this.state.get() == AsyncComputeScheduler.SchedulerState.RUNNING;
    }

    private void beginShutdown(final boolean immediate, final Duration gracePeriod) {
        synchronized (this.lifecycleLock) {
            final AsyncComputeScheduler.SchedulerState current = this.state.get();
            if (current == AsyncComputeScheduler.SchedulerState.NEW) {
                this.state.set(AsyncComputeScheduler.SchedulerState.TERMINATED);
                this.terminated.countDown();
                return;
            }
            if (current != AsyncComputeScheduler.SchedulerState.RUNNING) {
                return;
            }
            this.state.set(AsyncComputeScheduler.SchedulerState.SHUTTING_DOWN);
            this.queue.close();
            this.cancelAllQueued(ComputeCancelledException.Reason.SHUTDOWN, true);
            final DispatcherImpl pendingDispatcher = this.dispatcher;
            if (pendingDispatcher != null) {
                // carried entries have not started either; make sure they are cancelled even if their
                // worker never asks for work again
                pendingDispatcher.cancelAllCarried(ComputeCancelledException.Reason.SHUTDOWN, true);
            }
            final VirtualLane lane = this.virtualLane;
            if (lane != null) {
                if (immediate) {
                    lane.shutdownNow();
                } else {
                    lane.shutdown();
                }
            }
            final DynamicWorkerPool currentPool = this.pool;
            if (currentPool == null) {
                this.state.set(AsyncComputeScheduler.SchedulerState.TERMINATED);
                this.terminated.countDown();
                return;
            }
            // the stop is a write of the pool like any resize: same lock, and it freezes every later
            // writer so a decision taken a moment ago cannot grow the pool while it goes down
            synchronized (this.sizingLock) {
                this.sizingFrozen = true;
                if (immediate) {
                    currentPool.shutdownNow();
                } else {
                    currentPool.shutdown();
                }
            }
            final long graceNanos = Durations.toNanosSaturated(gracePeriod);
            final Thread thread = this.threads.named(
                this.settings.workers().threadNamePrefix() + "-shutdown",
                true
            ).newThread(() -> this.awaitAndTerminate(graceNanos));
            thread.setUncaughtExceptionHandler((failed, failure) ->
                LOG.log(System.Logger.Level.ERROR, "compute shutdown failed", failure));
            this.shutdownThread = thread;
            thread.start();
        }
    }

    /**
     * Waits for the runtime to drain, bounded by the grace period plus a fixed safety margin.
     *
     * <p>Every step is bounded. A component that refuses to stop is logged and the engine still
     * moves to {@code TERMINATED}: an operator must never end up with a scheduler that cannot be
     * shut down because one thread is wedged.
     *
     * @param graceNanos grace period in nanoseconds, already saturated
     */
    private void awaitAndTerminate(final long graceNanos) {
        try {
            final long deadline = Durations.deadline(
                Durations.deadline(System.nanoTime(), graceNanos),
                SHUTDOWN_SLACK_NANOS
            );
            this.stopJanitor();
            this.stopAdaptiveTimer();
            boolean abandoned = false;
            final DynamicWorkerPool currentPool = this.pool;
            if (currentPool != null) {
                final long graceLeft = Math.max(0L, deadline - System.nanoTime());
                abandoned |= !currentPool.awaitTermination(Duration.ofNanos(graceLeft));
            }
            final VirtualLane lane = this.virtualLane;
            if (lane != null) {
                final long graceLeft = Math.max(0L, deadline - System.nanoTime());
                abandoned |= !lane.awaitTermination(Duration.ofNanos(graceLeft));
            }
            if (abandoned) {
                // the grace period is over: abandon the running bodies instead of blocking shutdown
                // forever; they are never interrupted and complete after termination
                this.logAbandonedTasks();
            }
            // safety net: nothing may remain outside the queue after the workers stopped. completion
            // is deferred so a blocked dependent stage cannot wedge this thread either
            this.cancelAllQueued(ComputeCancelledException.Reason.SHUTDOWN, true);
            final DispatcherImpl currentDispatcher = this.dispatcher;
            if (currentDispatcher != null) {
                currentDispatcher.cancelAllCarried(ComputeCancelledException.Reason.SHUTDOWN, true);
            }
            final MetricsCollector collector = this.metricsCollector;
            if (collector != null) {
                // stops the sampler; hooks stay valid so an abandoned task can still finish its
                // counters when its body returns
                collector.close();
            }
            this.quota.reset();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            LOG.log(System.Logger.Level.WARNING, "compute shutdown was interrupted while waiting for the grace period");
        } finally {
            final ExecutorService completions = this.completionExecutor;
            if (completions != null) {
                // let already scheduled completions finish, but never wait for user code: the
                // workers are daemon virtual threads and a blocked one cannot keep the JVM alive
                completions.shutdown();
            }
            this.state.set(AsyncComputeScheduler.SchedulerState.TERMINATED);
            this.terminated.countDown();
        }
    }

    /**
     * Logs the tasks that are still running when the grace period expires.
     *
     * <p>They are not cancelled: the worker keeps executing the body and the handle is completed
     * normally when it returns, even though the scheduler is already terminated.
     */
    private void logAbandonedTasks() {
        final Map<String, Integer> perConsumer = new HashMap<>();
        int total = 0;
        for (final TaskHandle<?> handle : this.handles.values()) {
            if (handle.state() == ComputeTaskHandle.State.RUNNING) {
                perConsumer.merge(handle.consumerId(), 1, Integer::sum);
                total++;
            }
        }
        if (total == 0) {
            return;
        }
        LOG.log(System.Logger.Level.WARNING,
            "compute scheduler terminated with " + total + " task(s) still running after the grace period; "
                + "they are not interrupted and their futures complete after termination: " + perConsumer);
    }

    private void stopJanitor() {
        final QueueJanitor current = this.janitor;
        if (current != null && !current.stop(JANITOR_STOP_TIMEOUT)) {
            LOG.log(System.Logger.Level.WARNING,
                "compute janitor was still running after " + JANITOR_STOP_TIMEOUT + "; terminating anyway");
        }
    }

    private void stopAdaptiveTimer() {
        final AdaptiveConcurrencyController controller = this.adaptive;
        if (controller != null) {
            controller.stop();
        }
        final ScheduledExecutorService timer = this.adaptiveTimer;
        if (timer == null) {
            return;
        }
        timer.shutdownNow();
        try {
            if (!timer.awaitTermination(1L, TimeUnit.SECONDS)) {
                LOG.log(System.Logger.Level.WARNING,
                    "compute adaptive timer did not stop within one second; terminating anyway");
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private void abortStart() {
        synchronized (this.sizingLock) {
            // startup failed after the runtime existed: freeze sizing before the pool goes away, the
            // same way a normal shutdown does
            this.sizingFrozen = true;
        }
        this.stopAdaptiveTimer();
        this.stopJanitor();
        final VirtualLane lane = this.virtualLane;
        if (lane != null) {
            lane.shutdownNow();
        }
        final DynamicWorkerPool currentPool = this.pool;
        if (currentPool != null) {
            currentPool.shutdownNow();
        }
        final MetricsCollector collector = this.metricsCollector;
        if (collector != null) {
            collector.close();
        }
        final ExecutorService completions = this.completionExecutor;
        if (completions != null) {
            completions.shutdown();
        }
        this.state.set(AsyncComputeScheduler.SchedulerState.TERMINATED);
        this.terminated.countDown();
    }

    private void cancelAllQueued(final ComputeCancelledException.Reason reason, final boolean deferred) {
        final Collection<QueueEntry> drained = this.queue.clear();
        for (final QueueEntry entry : drained) {
            this.cancelQueued(entry, reason, deferred);
        }
    }

    private void cancelQueued(final QueueEntry entry, final ComputeCancelledException.Reason reason) {
        this.cancelQueued(entry, reason, false);
    }

    private void cancelQueued(
        final QueueEntry entry,
        final ComputeCancelledException.Reason reason,
        final boolean deferred
    ) {
        final DispatcherImpl currentDispatcher = this.dispatcher;
        if (currentDispatcher != null) {
            currentDispatcher.cancelQueued(entry, reason, deferred);
            return;
        }
        final TaskHandle<?> handle = (TaskHandle<?>) entry.handle();
        if (handle.completeCancelled(reason, deferred)) {
            final MetricsCollector collector = this.metricsCollector;
            if (collector != null) {
                collector.onCancelled(entry, reason);
            }
        }
    }

    private void removeQuotaIfIdle(final String consumerId) {
        if (!this.unregisteredConsumers.contains(consumerId)
            || this.registry.find(consumerId).isPresent()
            || this.quota.activeTasks(consumerId) != 0) {
            return;
        }
        this.unregisteredConsumers.remove(consumerId);
        try {
            this.quota.removeConsumer(consumerId);
        } catch (IllegalStateException _) {
            // a task slipped in between the active check and the removal; keep it for the next
            // terminal event, the accounting stays correct because the quota entry is still there.
            this.unregisteredConsumers.add(consumerId);
        }
    }

    private void onEvicted(final QueueEntry entry) {
        final DispatcherImpl currentDispatcher = this.dispatcher;
        if (currentDispatcher != null) {
            // this runs on the submitting thread inside offer; a dependent stage must not run there
            currentDispatcher.cancelQueued(entry, ComputeCancelledException.Reason.EVICTED, true);
            return;
        }
        final TaskHandle<?> handle = (TaskHandle<?>) entry.handle();
        if (handle.completeCancelled(ComputeCancelledException.Reason.EVICTED, true)) {
            final MetricsCollector collector = this.metricsCollector;
            if (collector != null) {
                collector.onCancelled(entry, ComputeCancelledException.Reason.EVICTED);
            }
        }
    }

    private SchedulerMetrics emptyMetrics() {
        return new SchedulerMetricsSnapshot(
            this.clock.instant(),
            // metrics collection is unconditional, so the snapshot always reports it as on
            true,
            0L,
            0L,
            0L,
            0L,
            0L,
            0L,
            0L,
            0,
            this.queue.capacity(),
            0,
            0,
            0,
            0,
            0,
            0.0d,
            0.0d,
            Double.NaN,
            Duration.ZERO,
            Duration.ZERO,
            Duration.ZERO,
            Duration.ZERO,
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            LatencyStats.empty(),
            LatencyStats.empty(),
            this.laneSnapshot(),
            List.of(),
            List.of(),
            Optional.of(this.reliefMetrics())
        );
    }
}
