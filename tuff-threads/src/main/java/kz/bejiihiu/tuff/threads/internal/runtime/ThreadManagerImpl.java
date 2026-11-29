package kz.bejiihiu.tuff.threads.internal.runtime;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import kz.bejiihiu.tuff.threads.CoverageLevel;
import kz.bejiihiu.tuff.threads.DegradedReason;
import kz.bejiihiu.tuff.threads.ExecutionPoolRegistry;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.PoolKind;
import kz.bejiihiu.tuff.threads.PoolSnapshot;
import kz.bejiihiu.tuff.threads.PoolSpec;
import kz.bejiihiu.tuff.threads.ResourceMetrics;
import kz.bejiihiu.tuff.threads.ResourceSnapshot;
import kz.bejiihiu.tuff.threads.ThreadFactoryProvider;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.ThreadResourceController;
import kz.bejiihiu.tuff.threads.ThreadSnapshot;
import kz.bejiihiu.tuff.threads.UnifiedThreadManager;
import kz.bejiihiu.tuff.threads.internal.impl.controller.ResourceControllerImpl;
import kz.bejiihiu.tuff.threads.internal.impl.metrics.ResourceMetricsImpl;
import kz.bejiihiu.tuff.threads.internal.impl.metrics.ResourceSampler;

/**
 * Read only facade over the assembled components.
 *
 * <p>Everything it returns is the real component, not a copy: a command that asks for pools gets the
 * registry, a lease goes to the controller. The only thing this class adds is the manager's own view of
 * degradation and a snapshot that carries it.
 *
 * <p>Degradation has two layers on purpose. The metrics sampler reports what it can see (an unreadable
 * CPU account, a probe that gives up). The manager reports what only it knows: which pools are only
 * observed, which configured management this runtime cannot deliver and whether the budget ledger had
 * to give up on something. The snapshot is the union, so an operator reading one object sees both.
 *
 * <p>The state is not the same question as the reason list. Observe only is a reason, not a failure:
 * chat and the generic background executor are owned by Paper and cannot be taken over, so they carry
 * {@link DegradedReason#OBSERVE_ONLY} and the manager is still {@link State#RUNNING}. Only a reason that
 * means "we promised more than we can deliver" moves the state to {@link State#DEGRADED}.
 */
public final class ThreadManagerImpl implements UnifiedThreadManager {

    /**
     * Reasons that mean the manager cannot honour its own configuration.
     *
     * <p>Everything else is either a coverage statement ({@code OBSERVE_ONLY}), a platform gap
     * ({@code NUMA_UNAVAILABLE}) or a named limitation of the pool owner
     * ({@code SCHEDULER_LIMITATION}): those belong in the snapshot, not in the state. An EDF region
     * scheduler cannot be resized on any Folia server, so treating that as degradation would keep
     * {@link State#DEGRADED} permanently on a perfectly healthy L2 machine. Load shedding is not in this
     * set either: it is the policy working as configured, and the reason it fired
     * ({@code CRITICAL_POOL_PRESSURE}) is what moves the state.
     */
    private static final Set<DegradedReason> DEGRADING = Set.of(
        DegradedReason.BUDGET_EXHAUSTED,
        DegradedReason.TOPOLOGY_UNKNOWN,
        DegradedReason.THREAD_CREATION_FAILED,
        DegradedReason.POOL_UNRESPONSIVE,
        DegradedReason.CONFIG_CONFLICT,
        DegradedReason.CRITICAL_POOL_PRESSURE
    );

    private final ThreadManagementSettings settings;
    private final ExecutionPoolRegistry pools;
    private final ResourceControllerImpl resources;
    private final ThreadFactoryProvider threadFactory;
    private final ResourceMetricsImpl metrics;
    private final ResourceSampler sampler;

    private volatile Phase phase = Phase.NEW;

    ThreadManagerImpl(
        final ThreadManagementSettings settings,
        final ExecutionPoolRegistry pools,
        final ResourceControllerImpl resources,
        final ThreadFactoryProvider threadFactory,
        final ResourceMetricsImpl metrics,
        final ResourceSampler sampler
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.resources = Objects.requireNonNull(resources, "resources");
        this.threadFactory = Objects.requireNonNull(threadFactory, "threadFactory");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.sampler = Objects.requireNonNull(sampler, "sampler");
    }

    @Override
    public ThreadManagementSettings settings() {
        return this.settings;
    }

    @Override
    public ExecutionPoolRegistry pools() {
        return this.pools;
    }

    @Override
    public ThreadResourceController resources() {
        return this.resources;
    }

    @Override
    public ThreadFactoryProvider threadFactory() {
        return this.threadFactory;
    }

    @Override
    public ResourceMetrics metrics() {
        return this.metrics;
    }

    @Override
    public State state() {
        return switch (this.phase) {
            case NEW -> State.NEW;
            case STARTED -> this.degrading() ? State.DEGRADED : State.RUNNING;
            case SHUTTING_DOWN -> State.SHUTTING_DOWN;
            case STOPPED -> State.STOPPED;
        };
    }

    /**
     * Takes a snapshot and folds the manager's own reasons into it.
     *
     * <p>Measured values are exactly what the metrics layer saw; only the reason lists grow. A pool that
     * is observed only says so in its own entry, and the union at the top carries the same fact for an
     * operator who reads the summary first.
     *
     * @return the snapshot, never {@code null}
     */
    @Override
    public ResourceSnapshot snapshot() {
        final ResourceSnapshot measured = this.metrics.snapshot();
        final Set<DegradedReason> managerReasons = this.managementReasons();
        final Set<DegradedReason> allReasons = new LinkedHashSet<>(measured.degradedReasons());
        allReasons.addAll(managerReasons);
        if (!this.isRunning()) {
            allReasons.add(DegradedReason.NOT_RUNNING);
        }
        final List<PoolSnapshot> poolSnapshots = new ArrayList<>(measured.pools().size());
        for (final PoolSnapshot pool : measured.pools()) {
            final Set<DegradedReason> reasons = new LinkedHashSet<>(pool.degradedReasons());
            reasons.addAll(this.specReasons(pool.spec()));
            poolSnapshots.add(withReasons(pool, reasons));
        }
        return new ResourceSnapshot(
            measured.capturedAt(),
            measured.usableCores(),
            measured.reservedCores(),
            measured.totalThreads(),
            measured.activeThreads(),
            measured.idleThreads(),
            measured.peakThreads(),
            measured.creationRatePerSecond(),
            measured.terminationRatePerSecond(),
            measured.processCpuLoad(),
            poolSnapshots,
            measured.threads(),
            allReasons,
            measured.budgetLedger(),
            measured.shedding()
        );
    }

    @Override
    public Optional<PoolId> poolOf(final Thread thread) {
        return this.threadFactory.poolOf(thread);
    }

    /**
     * Returns every reason a pool or the manager reported.
     *
     * <p>This is the informational list, not a health check: {@link State#RUNNING} with a non empty set
     * is normal while the service pools are observed only. Use {@link #degraded()} for the health
     * question and the set for the "why is this pool not managed" question.
     *
     * @return an immutable set of reasons, empty only when nothing is registered and nothing was measured
     */
    @Override
    public Set<DegradedReason> degradedReasons() {
        final Set<DegradedReason> reasons = new LinkedHashSet<>(this.managementReasons());
        reasons.addAll(this.metrics.snapshot().degradedReasons());
        if (!this.isRunning()) {
            reasons.add(DegradedReason.NOT_RUNNING);
        }
        return Set.copyOf(reasons);
    }

    /**
     * Scans the JVM for threads that no pool accounts for.
     *
     * <p>One pass walks the root thread group and allocates one record per finding, without stack
     * traces. The thread layer's background refresher calls it once per second; it must never be called
     * from a region tick thread, and the regular snapshot is still built without it, so a caller that
     * only needs pools pays nothing for the enumeration.
     *
     * @return an immutable list in thread id order, possibly empty
     */
    public List<ThreadSnapshot> scanUnregistered() {
        return this.sampler.scanUnregistered();
    }

    /**
     * Returns the lifecycle phase the runtime drives.
     *
     * @return the phase, never {@code null}
     */
    Phase phase() {
        return this.phase;
    }

    /**
     * Marks the manager as accepting work.
     *
     * <p>Called by the runtime after the default pools are registered, never by a plugin.
     */
    void markStarted() {
        this.phase = Phase.STARTED;
    }

    /**
     * Marks the manager as no longer accepting new work.
     *
     * <p>Called at the beginning of shutdown, before anything is closed, so a concurrent factory call
     * sees a state that already says no.
     */
    void markShuttingDown() {
        this.phase = Phase.SHUTTING_DOWN;
    }

    /**
     * Marks the manager as stopped for good.
     */
    void markStopped() {
        this.phase = Phase.STOPPED;
    }

    /**
     * Checks whether any reason means the manager cannot deliver what it promised.
     *
     * @return {@code true} when a degrading reason is present
     */
    private boolean degrading() {
        for (final DegradedReason reason : this.managementReasons()) {
            if (DEGRADING.contains(reason)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Collects the reasons the manager itself can see.
     *
     * <p>Three sources, one set: what each spec implies about coverage and configuration, what the
     * budget ledger could not honour, and what the controller measured - a critical pool under pressure
     * is a measurement of the moment, so a `state()` that ignored it would disagree with `degraded:`.
     *
     * @return the reasons, empty before the first registration
     */
    private Set<DegradedReason> managementReasons() {
        final Set<DegradedReason> reasons = new LinkedHashSet<>();
        for (final PoolSpec spec : this.pools.specs()) {
            reasons.addAll(this.specReasons(spec));
            reasons.addAll(this.resources.degradedReasons(spec.id()));
        }
        if (!this.pools.ids().isEmpty()) {
            if (this.resources.plan().shortfall()) {
                reasons.add(DegradedReason.BUDGET_EXHAUSTED);
            }
            if (this.resources.plan().criticalOvercommit()) {
                reasons.add(DegradedReason.CRITICAL_OVERCOMMIT);
            }
        }
        return reasons;
    }

    /**
     * Maps one pool to the reasons its spec and the configuration imply.
     *
     * <p>Observe only is reserved for the pools this layer genuinely cannot manage. A shallow spec for
     * a kind the layer always ends up managing is a bootstrapping step, not a coverage statement, and
     * saying "observed only" there would hide the gap instead of naming it.
     *
     * @param spec registered pool
     * @return the reasons for that pool
     */
    private Set<DegradedReason> specReasons(final PoolSpec spec) {
        final Set<DegradedReason> reasons = new LinkedHashSet<>();
        if (spec.coverage() == CoverageLevel.L1 && !alwaysManaged(spec.kind())) {
            reasons.add(DegradedReason.OBSERVE_ONLY);
        }
        final boolean configured = this.managesKind(spec, reasons);
        if (spec.managesCapacity() && !configured) {
            reasons.add(DegradedReason.CONFIG_CONFLICT);
        }
        return reasons;
    }

    /**
     * Checks whether the layer always ends up managing a kind of pool.
     *
     * <p>Region execution, chunk, io and network are wrapped at L2 by this runtime; compute and its
     * virtual lane are registered at L4 by the compute adapter. Chat, the generic background executor
     * and short lived services are the only pools Paper keeps entirely to itself, so those are the
     * only ones where L1 is the honest final answer.
     *
     * @param kind pool kind
     * @return {@code true} for every kind except {@link PoolKind#SERVICE}
     */
    private static boolean alwaysManaged(final PoolKind kind) {
        return kind != PoolKind.SERVICE;
    }

    /**
     * Adds the configuration driven reasons for a pool.
     *
     * @param spec    registered pool
     * @param reasons set to add to
     * @return {@code true} when the configuration asks this runtime to manage that kind
     */
    private boolean managesKind(final PoolSpec spec, final Set<DegradedReason> reasons) {
        return switch (spec.kind()) {
            case REGION_EXECUTION -> {
                if (this.settings.regionExecution().scheduler()
                    == ThreadManagementSettings.RegionScheduler.EDF) {
                    // EDF cannot be resized, so L2 is as deep as this integration can promise
                    reasons.add(DegradedReason.SCHEDULER_LIMITATION);
                }
                yield true;
            }
            case COMPUTE, VIRTUAL -> {
                if (!spec.coverage().managesThreads()) {
                    // the compute adapter owns the L4 spec and the budget; until it registers, the
                    // configuration asks for management this runtime cannot provide
                    reasons.add(DegradedReason.CONFIG_CONFLICT);
                }
                yield true;
            }
            case CHUNK, IO, NETWORK -> true;
            case SERVICE -> false;
        };
    }

    /**
     * Rebuilds a pool snapshot with an extended reason list.
     *
     * @param pool    measured pool snapshot
     * @param reasons reasons to publish
     * @return the copy
     */
    private static PoolSnapshot withReasons(final PoolSnapshot pool, final Set<DegradedReason> reasons) {
        return new PoolSnapshot(
            pool.spec(),
            pool.aliveThreads(),
            pool.coreThreads(),
            pool.activeThreads(),
            pool.idleThreads(),
            pool.queuedTasks(),
            pool.queueCapacity(),
            pool.submittedTasks(),
            pool.completedTasks(),
            pool.rejectedTasks(),
            pool.cpuLoad(),
            pool.saturation(),
            List.copyOf(reasons),
            pool.regionMetrics()
        );
    }

    /**
     * Lifecycle phase of the runtime behind this facade.
     */
    enum Phase {

        /**
         * Constructed, nothing registered.
         */
        NEW,

        /**
         * Accepting registration, factories and leases.
         */
        STARTED,

        /**
         * Shutdown in progress.
         */
        SHUTTING_DOWN,

        /**
         * Stopped for good.
         */
        STOPPED
    }
}
