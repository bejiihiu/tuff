package kz.bejiihiu.tuff.threads;

import java.util.Objects;

/**
 * Immutable configuration model of the {@code thread-management} section.
 *
 * <p>Every feature of the thread layer is always on. What remains in this tree are limits: the cores
 * kept away from managed pools, a global cap on concurrently leased tasks, the region thread count
 * the layer models, the Kairos fund ceiling and the two metrics detail switches. There is no key that
 * disables the manager, a pool, the sampler, the monitor or load shedding - those used to be switches
 * and are now unconditional behaviour.
 *
 * <p>The record mirrors the YAML tree one to one, so a loader only has to translate values and call
 * one constructor. Every nested record validates itself; an instance of this type can be handed to
 * the manager without further checking. Sizing values use {@code -1} for "let the manager decide", and
 * thread counts are counts of threads, not cores: the controller resolves cores from the topology and
 * the reserve, then applies the counts.
 *
 * <p>The accessors that used to expose a removed switch are kept as deprecated constants for one
 * release window so callers outside this module keep compiling. They always answer the always-on
 * value and nothing in the layer branches on them any more.
 *
 * <p>The whole section is restart only, and the model does not pretend otherwise. The bootstrap parses
 * it once, the runtime registers its pool set and bakes its sampling policy in {@code start()}, and no
 * reconfigure call reaches a live manager: a changed key is listed by {@code /tuff reload} as "takes
 * effect after a restart", never applied on the fly.
 *
 * @param resources       processor reserve and global concurrency limits
 * @param lifecycle       thread creation policy; kept as a marker, both old switches are unconditional
 * @param regionExecution how Folia's region tick pool is treated
 * @param asyncCompute    the compute pool's tick pressure policy
 * @param executionPools  the specialised pools; kept as a marker, they are all managed
 * @param metrics         which metrics are published
 */
public record ThreadManagementSettings(
    Resources resources,
    Lifecycle lifecycle,
    RegionExecution regionExecution,
    AsyncCompute asyncCompute,
    Pools executionPools,
    Metrics metrics
) {

    /**
     * Validates the configuration tree.
     *
     * @throws NullPointerException if a section is {@code null}
     */
    public ThreadManagementSettings {
        Objects.requireNonNull(resources, "resources");
        Objects.requireNonNull(lifecycle, "lifecycle");
        Objects.requireNonNull(regionExecution, "regionExecution");
        Objects.requireNonNull(asyncCompute, "asyncCompute");
        Objects.requireNonNull(executionPools, "executionPools");
        Objects.requireNonNull(metrics, "metrics");
    }

    /**
     * Creates the settings of a reader that still passes the removed {@code enabled} switch.
     *
     * @param enabled         ignored, the manager always runs
     * @param resources       processor reserve and global limits
     * @param lifecycle       thread creation policy
     * @param regionExecution how the region tick pool is treated
     * @param asyncCompute    tick pressure policy of the compute pool
     * @param executionPools  specialised pools
     * @param metrics         metrics detail switches
     * @deprecated the manager has no off switch; call the canonical constructor instead.
     */
    @Deprecated(forRemoval = true)
    public ThreadManagementSettings(
        final boolean enabled,
        final Resources resources,
        final Lifecycle lifecycle,
        final RegionExecution regionExecution,
        final AsyncCompute asyncCompute,
        final Pools executionPools,
        final Metrics metrics
    ) {
        this(resources, lifecycle, regionExecution, asyncCompute, executionPools, metrics);
    }

    /**
     * Returns the defaults that match a fresh {@code config/tuff.yml}.
     *
     * <p>Every feature is on: pools are managed, region execution is wrapped, Kairos is elastic and
     * metrics are sampled. Only the numeric limits are chosen here.
     *
     * @return the default settings
     */
    public static ThreadManagementSettings defaults() {
        return new ThreadManagementSettings(
            Resources.defaults(),
            Lifecycle.defaults(),
            RegionExecution.defaults(),
            AsyncCompute.defaults(),
            Pools.defaults(),
            Metrics.defaults()
        );
    }

    /**
     * Reports that the manager runs.
     *
     * @return always {@code true}
     * @deprecated there is no disabled manager any more; the accessor only keeps old callers compiling.
     */
    @Deprecated(forRemoval = true)
    public boolean enabled() {
        return true;
    }

    /**
     * Reports whether capacity is managed somewhere.
     *
     * @return always {@code true}
     * @deprecated every pool is managed, so the question has one answer; keep the enum free of it.
     */
    @Deprecated(forRemoval = true)
    public boolean anyManagementEnabled() {
        return true;
    }

    /**
     * Reports whether the compute engine's capacity is managed by the thread layer.
     *
     * @return always {@code true}
     * @deprecated the compute pool is always managed; the adapter decides how, not a key.
     */
    @Deprecated(forRemoval = true)
    public boolean computeManaged() {
        return true;
    }

    /**
     * Returns the tick pressure policy of the compute pool.
     *
     * <p>The policy is nested in the compute section because it is a compute decision: the pool gives
     * cores back while regions lag and takes them back when the regions are calm. It is a convenience
     * accessor, not a second setting.
     *
     * @return the tick pressure policy, never {@code null}
     */
    public AsyncCompute.TickPressure tickPressure() {
        return this.asyncCompute.tickPressure();
    }

    /**
     * Processor reserve and global limits.
     *
     * @param reserveCores       cores never handed to managed pools, kept for GC, JIT, the kernel and
     *                           unexpected work; zero is legal but risky on small machines
     * @param maxConcurrentTasks global cap on concurrently executing leased tasks, or {@code -1} for no
     *                           explicit cap; pools still apply their own limits on top
     */
    public record Resources(int reserveCores, int maxConcurrentTasks) {

        /**
         * Validates the resource settings.
         *
         * @throws IllegalArgumentException if a count is outside its range
         */
        public Resources {
            if (reserveCores < 0) {
                throw new IllegalArgumentException("reserveCores must not be negative, got " + reserveCores);
            }
            if (maxConcurrentTasks != -1 && maxConcurrentTasks < 1) {
                throw new IllegalArgumentException(
                    "maxConcurrentTasks must be -1 or at least 1, got " + maxConcurrentTasks
                );
            }
        }

        /**
         * Creates resource settings of a reader that still passes the removed topology switch.
         *
         * @param cpuAware           ignored, sizing is always topology aware
         * @param reserveCores       cores kept out of the managed budget
         * @param maxConcurrentTasks global cap on concurrent leased tasks, or {@code -1}
         * @param loadShedding       ignored, load shedding is always evaluated
         * @deprecated the switch is gone; only the numbers are part of the schema.
         */
        @Deprecated(forRemoval = true)
        public Resources(
            final boolean cpuAware,
            final int reserveCores,
            final int maxConcurrentTasks,
            final boolean loadShedding
        ) {
            this(reserveCores, maxConcurrentTasks);
        }

        /**
         * Creates resource settings of a reader that predates the shedding switch.
         *
         * @param cpuAware           ignored, sizing is always topology aware
         * @param reserveCores       cores kept out of the managed budget
         * @param maxConcurrentTasks global cap on concurrent leased tasks, or {@code -1}
         * @deprecated the topology switch is gone; call the canonical constructor instead.
         */
        @Deprecated(forRemoval = true)
        public Resources(final boolean cpuAware, final int reserveCores, final int maxConcurrentTasks) {
            this(reserveCores, maxConcurrentTasks);
        }

        /**
         * Reports that sizing reads the live topology.
         *
         * @return always {@code true}
         * @deprecated sizing has no static-table mode any more.
         */
        @Deprecated(forRemoval = true)
        public boolean cpuAware() {
            return true;
        }

        /**
         * Reports that the load shedding policy is configured.
         *
         * @return always {@code true}
         * @deprecated the policy is always evaluated; whether it can fire is {@code SheddingReport.state()}.
         */
        @Deprecated(forRemoval = true)
        public boolean loadShedding() {
            return true;
        }

        /**
         * Returns the default resource settings.
         *
         * @return one reserved core and no global task cap
         */
        public static Resources defaults() {
            return new Resources(1, -1);
        }
    }

    /**
     * Thread creation and monitoring policy.
     *
     * <p>The record is a marker: new server owned threads always come from the central factory and
     * thread state is always sampled. It exists so the outer tree keeps its shape for one release.
     */
    public record Lifecycle() {

        /**
         * Creates the lifecycle policy of a reader that still passes the removed switches.
         *
         * @param centralizedThreadFactory ignored, the factory is mandatory
         * @param monitorThreads           ignored, monitoring is always on
         * @deprecated there is nothing left to configure here.
         */
        @Deprecated(forRemoval = true)
        public Lifecycle(final boolean centralizedThreadFactory, final boolean monitorThreads) {
            this();
        }

        /**
         * Reports that new server owned threads come from the provider.
         *
         * @return always {@code true}
         * @deprecated the rule has no switch.
         */
        @Deprecated(forRemoval = true)
        public boolean centralizedThreadFactory() {
            return true;
        }

        /**
         * Reports that thread states are sampled.
         *
         * @return always {@code true}
         * @deprecated monitoring has no switch.
         */
        @Deprecated(forRemoval = true)
        public boolean monitorThreads() {
            return true;
        }

        /**
         * Returns the default lifecycle policy.
         *
         * @return the marker instance
         */
        public static Lifecycle defaults() {
            return new Lifecycle();
        }
    }

    /**
     * Treatment of Folia's region tick pool.
     *
     * <p>Region execution is the most constrained lane. Its threads carry region context, its scheduler
     * owns tick order and its EDF variant cannot be resized without a restart. The layer always wraps
     * the tick body so the pool is registered at L2 while it runs; the tick model itself stays Folia's.
     *
     * @param scheduler   scheduler variant Folia runs, mirrored from {@code paper-global.yml}; this is
     *                    not a {@code tuff.yml} key and the layer never selects it
     * @param threads     fixed tick thread count, or {@code -1} for Folia's automatic formula; restart
     *                    only while the scheduler is EDF
     * @param kairos      limits of the Kairos fund
     * @param metricsJfr  whether every executed tick body is recorded as a JFR event, whatever scheduler
     *                    ran it
     */
    public record RegionExecution(
        RegionScheduler scheduler,
        int threads,
        Kairos kairos,
        boolean metricsJfr
    ) {

        /**
         * Validates the region execution settings.
         *
         * @throws NullPointerException     if the scheduler or the Kairos section is {@code null}
         * @throws IllegalArgumentException if the thread count is out of range
         */
        public RegionExecution {
            Objects.requireNonNull(scheduler, "scheduler");
            Objects.requireNonNull(kairos, "kairos");
            if (threads != -1 && threads < 1) {
                throw new IllegalArgumentException("threads must be -1 or at least 1, got " + threads);
            }
        }

        /**
         * Creates region settings of a reader that still passes the removed switches and the grid
         * exponent.
         *
         * @param managed                 ignored, the pool is always registered at L2
         * @param preserveFoliaScheduling ignored, Folia always owns tick order
         * @param scheduler               scheduler variant Folia runs
         * @param threads                 fixed tick thread count, or {@code -1}
         * @param gridExponent            ignored, the grid belongs to {@code paper-global.yml}
         * @param kairosUnstable          ignored, the Kairos path has no opt in
         * @param kairos                  limits of the Kairos fund
         * @param metricsJfr              whether every tick body is recorded
         * @deprecated the switches and the grid exponent are gone; only the numbers remain.
         */
        @Deprecated(forRemoval = true)
        public RegionExecution(
            final boolean managed,
            final boolean preserveFoliaScheduling,
            final RegionScheduler scheduler,
            final int threads,
            final int gridExponent,
            final boolean kairosUnstable,
            final Kairos kairos,
            final boolean metricsJfr
        ) {
            this(scheduler, threads, kairos, metricsJfr);
        }

        /**
         * Creates region settings without the per-tick recording switch.
         *
         * @param managed                 ignored
         * @param preserveFoliaScheduling ignored
         * @param scheduler               scheduler variant Folia runs
         * @param threads                 fixed tick thread count, or {@code -1}
         * @param gridExponent            ignored
         * @param kairosUnstable          ignored
         * @param kairos                  limits of the Kairos fund
         * @deprecated the switches are gone; recording is a diagnostics key, not a region switch.
         */
        @Deprecated(forRemoval = true)
        public RegionExecution(
            final boolean managed,
            final boolean preserveFoliaScheduling,
            final RegionScheduler scheduler,
            final int threads,
            final int gridExponent,
            final boolean kairosUnstable,
            final Kairos kairos
        ) {
            this(scheduler, threads, kairos, false);
        }

        /**
         * Creates region settings without Kairos limits and recording.
         *
         * @param managed                 ignored
         * @param preserveFoliaScheduling ignored
         * @param scheduler               scheduler variant Folia runs
         * @param threads                 fixed tick thread count, or {@code -1}
         * @param gridExponent            ignored
         * @param kairosUnstable          ignored
         * @deprecated the switches are gone; call the canonical constructor instead.
         */
        @Deprecated(forRemoval = true)
        public RegionExecution(
            final boolean managed,
            final boolean preserveFoliaScheduling,
            final RegionScheduler scheduler,
            final int threads,
            final int gridExponent,
            final boolean kairosUnstable
        ) {
            this(scheduler, threads, Kairos.defaults(), false);
        }

        /**
         * Reports that the region pool is registered at L2.
         *
         * @return always {@code true}
         * @deprecated there is no observation-only registration any more.
         */
        @Deprecated(forRemoval = true)
        public boolean managed() {
            return true;
        }

        /**
         * Reports that Folia keeps tick order.
         *
         * @return always {@code true}
         * @deprecated the invariant has no switch; turning it off was never supported.
         */
        @Deprecated(forRemoval = true)
        public boolean preserveFoliaScheduling() {
            return true;
        }

        /**
         * Reports that the experimental Kairos path may start.
         *
         * @return always {@code true}
         * @deprecated the opt in is gone; the scheduler is chosen in {@code paper-global.yml}.
         */
        @Deprecated(forRemoval = true)
        public boolean kairosUnstable() {
            return true;
        }

        /**
         * Returns the default region execution settings.
         *
         * @return EDF, automatic thread count, default Kairos limits, no per-tick recording
         */
        public static RegionExecution defaults() {
            return new RegionExecution(RegionScheduler.EDF, -1, Kairos.defaults(), false);
        }

        /**
         * Limits of the Kairos fund.
         *
         * <p>The floor is the existing {@code region-execution.threads}; this section only describes
         * what happens above it. The fund is always elastic: it grows while regions wait and retires
         * idle runners afterwards.
         *
         * @param maxThreads         ceiling of the fund, or {@code -1} for the core count rule
         * @param keepAliveSeconds   how long a runner must sit idle before it may be retired
         * @param spawnRatePerSecond how many new tick threads the supervisor may start per second
         */
        public record Kairos(int maxThreads, int keepAliveSeconds, int spawnRatePerSecond) {

            /**
             * Validates the Kairos limits.
             *
             * @throws IllegalArgumentException if a limit is out of range
             */
            public Kairos {
                if (maxThreads != -1 && maxThreads < 1) {
                    throw new IllegalArgumentException("maxThreads must be -1 or at least 1, got " + maxThreads);
                }
                if (keepAliveSeconds < 1) {
                    throw new IllegalArgumentException("keepAliveSeconds must be at least 1, got " + keepAliveSeconds);
                }
                if (spawnRatePerSecond < 1) {
                    throw new IllegalArgumentException(
                        "spawnRatePerSecond must be at least 1, got " + spawnRatePerSecond
                    );
                }
            }

            /**
             * Creates the fund limits of a reader that still passes the removed elasticity switch.
             *
             * @param elastic              ignored, the fund is always elastic
             * @param maxThreads           ceiling of the fund, or {@code -1}
             * @param keepAliveSeconds     idle time before a runner may retire
             * @param spawnRatePerSecond   new tick threads the supervisor may start per second
             * @deprecated the fund has no fixed mode any more.
             */
            @Deprecated(forRemoval = true)
            public Kairos(
                final boolean elastic,
                final int maxThreads,
                final int keepAliveSeconds,
                final int spawnRatePerSecond
            ) {
                this(maxThreads, keepAliveSeconds, spawnRatePerSecond);
            }

            /**
             * Reports whether the fund may grow and shrink.
             *
             * @return always {@code true}
             * @deprecated the fixed fund was a prototype mode, not a supported deployment.
             */
            @Deprecated(forRemoval = true)
            public boolean elastic() {
                return true;
            }

            /**
             * Returns the shipped limits: ceiling from the core count and a thirty second keep alive.
             *
             * @return the default limits
             */
            public static Kairos defaults() {
                return new Kairos(-1, 30, 10);
            }
        }
    }

    /**
     * Scheduler variant of the region tick pool.
     *
     * <p>The value is a mirror of {@code paper-global.yml} {@code threaded-regions.scheduler}, read by
     * the bootstrap; the layer reports it and never chooses it.
     */
    public enum RegionScheduler {

        /**
         * Earliest deadline first, Folia's default. No live resize: a thread count change needs a
         * restart.
         */
        EDF,

        /**
         * Work stealing, Folia's alternative. Supports live resize, including per NUMA node allocation,
         * but changes the identity of threads when it happens.
         */
        WORK_STEALING,

        /**
         * Tuff's own deadline scheduler with an elastic fund.
         */
        KAIROS
    }

    /**
     * Treatment of the compute engine's platform pool.
     *
     * <p>The compute engine already owns its queue, priorities and fairness. UTMI only decides how much
     * capacity it may take and when it has to yield. Virtual thread limits stay in the existing
     * {@code async-compute} section; this record does not duplicate them.
     *
     * @param tickPressure whether the pool yields cores while regions lag; the policy always runs
     */
    public record AsyncCompute(TickPressure tickPressure) {

        /**
         * Validates the compute settings.
         *
         * @throws NullPointerException if {@code tickPressure} is {@code null}
         */
        public AsyncCompute {
            Objects.requireNonNull(tickPressure, "tickPressure");
        }

        /**
         * Creates compute settings of a reader that still passes the removed switches.
         *
         * @param managed      ignored, the pool is always managed
         * @param maxThreads   ignored, the worker keys of {@code async-compute} own the ceiling
         * @param tickPressure the pressure policy
         * @deprecated the aliases and the duplicate ceiling are gone.
         */
        @Deprecated(forRemoval = true)
        public AsyncCompute(final boolean managed, final int maxThreads, final TickPressure tickPressure) {
            this(tickPressure);
        }

        /**
         * Creates compute settings with the default tick pressure policy.
         *
         * @param managed    ignored
         * @param maxThreads ignored
         * @deprecated the switches are gone; call the canonical constructor instead.
         */
        @Deprecated(forRemoval = true)
        public AsyncCompute(final boolean managed, final int maxThreads) {
            this(TickPressure.defaults());
        }

        /**
         * Reports that the compute pool is managed by this layer.
         *
         * @return always {@code true}
         * @deprecated the adapter always registers the pool.
         */
        @Deprecated(forRemoval = true)
        public boolean managed() {
            return true;
        }

        /**
         * Returns the ceiling recorded on the observed compute pool spec.
         *
         * @return always {@code -1}: the engine's worker keys own the real ceiling
         * @deprecated the duplicate ceiling was never read by the engine.
         */
        @Deprecated(forRemoval = true)
        public int maxThreads() {
            return -1;
        }

        /**
         * Returns the default compute settings.
         *
         * @return the shipped tick pressure policy
         */
        public static AsyncCompute defaults() {
            return new AsyncCompute(TickPressure.defaults());
        }

        /**
         * Policy of the compute pool under region pressure.
         *
         * <p>The signal is the region summary the thread layer already samples: the share of regions
         * below 18 TPS, the slowest region's TPS and the worst single tick. While regions lag the
         * compute budget is lowered by {@code reserve} cores, step by step; when the regions are calm
         * for {@code exitWindows} consecutive samples the reserve is released one step at a time.
         *
         * <p>Every window is the refresh interval of the thread sampler (one second), so the times
         * below are approximate.
         *
         * @param enterLagFraction  share of regions that must be below {@code LAG_TPS} to enter
         *                          pressure, in {@code (0, 1]}; a single lagging region of four is
         *                          {@code 0.25}
         * @param enterMinTps       slowest region TPS below which pressure starts even when the lag
         *                          share is zero
         * @param exitMinTps        slowest region TPS at or above which a sample counts as calm; must
         *                          not be below {@code enterMinTps}, the gap is the hysteresis band
         * @param exitWindows       consecutive calm samples needed before the reserve is released
         * @param cooldownSeconds   minimum time between two reserve changes, so a sawtooth cannot move
         *                          the pool every second
         * @param maxReserveCores   most cores the pool may give up, before the owner's own floor
         * @param stepCores         cores moved per decision; one means a ramp, not a jump
         */
        public record TickPressure(
            double enterLagFraction,
            double enterMinTps,
            double exitMinTps,
            int exitWindows,
            int cooldownSeconds,
            int maxReserveCores,
            int stepCores
        ) {

            /**
             * Validates the pressure policy.
             *
             * @throws IllegalArgumentException if a threshold is outside its range or the band is
             *                                  inverted
             */
            public TickPressure {
                if (!(enterLagFraction > 0.0d) || enterLagFraction > 1.0d) {
                    throw new IllegalArgumentException(
                        "enterLagFraction must be in (0, 1], got " + enterLagFraction
                    );
                }
                if (!(enterMinTps > 0.0d) || enterMinTps > 20.0d) {
                    throw new IllegalArgumentException("enterMinTps must be in (0, 20], got " + enterMinTps);
                }
                if (!(exitMinTps > 0.0d) || exitMinTps > 20.0d) {
                    throw new IllegalArgumentException("exitMinTps must be in (0, 20], got " + exitMinTps);
                }
                if (exitMinTps < enterMinTps) {
                    throw new IllegalArgumentException(
                        "exitMinTps must not be below enterMinTps: " + exitMinTps + " < " + enterMinTps
                    );
                }
                if (exitWindows < 1) {
                    throw new IllegalArgumentException("exitWindows must be at least 1, got " + exitWindows);
                }
                if (cooldownSeconds < 1) {
                    throw new IllegalArgumentException("cooldownSeconds must be at least 1, got " + cooldownSeconds);
                }
                if (maxReserveCores < 1) {
                    throw new IllegalArgumentException("maxReserveCores must be at least 1, got " + maxReserveCores);
                }
                if (stepCores < 1 || stepCores > maxReserveCores) {
                    throw new IllegalArgumentException(
                        "stepCores must be in [1, " + maxReserveCores + "], got " + stepCores
                    );
                }
            }

            /**
             * Creates the policy of a reader that still passes the removed switch.
             *
             * @param enabled           ignored, the policy is always evaluated
             * @param enterLagFraction  lag share that starts pressure
             * @param enterMinTps       slowest region TPS that starts pressure
             * @param exitMinTps        slowest region TPS that counts as calm
             * @param exitWindows       calm samples needed before a core is returned
             * @param cooldownSeconds   minimum time between two reserve changes
             * @param maxReserveCores   most cores the pool may give up
             * @param stepCores         cores moved per decision
             * @deprecated the policy has no off switch.
             */
            @Deprecated(forRemoval = true)
            public TickPressure(
                final boolean enabled,
                final double enterLagFraction,
                final double enterMinTps,
                final double exitMinTps,
                final int exitWindows,
                final int cooldownSeconds,
                final int maxReserveCores,
                final int stepCores
            ) {
                this(enterLagFraction, enterMinTps, exitMinTps, exitWindows, cooldownSeconds, maxReserveCores, stepCores);
            }

            /**
             * Reports that the pressure policy runs.
             *
             * @return always {@code true}
             * @deprecated the policy is always evaluated; a calm cluster simply never moves it.
             */
            @Deprecated(forRemoval = true)
            public boolean enabled() {
                return true;
            }

            /**
             * Returns the shipped policy.
             *
             * @return a quarter of the regions lagging or a region below 19 TPS starts it, three calm
             *     samples at 19.5 TPS release it, at most two cores move one at a time
             */
            public static TickPressure defaults() {
                return new TickPressure(0.25d, 19.0d, 19.5d, 3, 5, 2, 1);
            }

            /**
             * Returns the minimum time between two reserve changes.
             *
             * @return the cooldown in nanoseconds
             */
            public long cooldownNanos() {
                return this.cooldownSeconds * 1_000_000_000L;
            }
        }
    }

    /**
     * Treatment of the execution pools that are not region execution.
     *
     * <p>Network, chunk system and compute each keep their own threads, queue and lifecycle; they are
     * always registered at L2. The sections stay in the tree as markers for one release so the
     * remaining callers that ask "is this pool managed" keep compiling.
     *
     * @param network      network event loop pools
     * @param chunkSystem  chunk generation and chunk IO pools
     * @param compute      platform workers and the virtual lane of the compute engine
     */
    public record Pools(PoolSettings network, PoolSettings chunkSystem, PoolSettings compute) {

        /**
         * Validates the pool settings.
         *
         * @throws NullPointerException if a section is {@code null}
         */
        public Pools {
            Objects.requireNonNull(network, "network");
            Objects.requireNonNull(chunkSystem, "chunkSystem");
            Objects.requireNonNull(compute, "compute");
        }

        /**
         * Creates the pool settings of a configuration that predates the compute section.
         *
         * @param network      network event loop pools
         * @param chunkSystem  chunk generation and chunk IO pools
         * @throws NullPointerException if a section is {@code null}
         * @deprecated the compute section has no keys left, the marker is always the same.
         */
        @Deprecated(forRemoval = true)
        public Pools(final PoolSettings network, final PoolSettings chunkSystem) {
            this(network, chunkSystem, PoolSettings.defaults());
        }

        /**
         * Returns the default settings for the specialised pools.
         *
         * @return the marker instance of every pool
         */
        public static Pools defaults() {
            return new Pools(PoolSettings.defaults(), PoolSettings.defaults(), PoolSettings.defaults());
        }
    }

    /**
     * Treatment of one specialised pool.
     *
     * <p>The record is a marker: the pool is always registered at L2 and its specialisation is never
     * traded away. Owners still create their own threads; this is a registration claim, not a merge.
     */
    public record PoolSettings() {

        /**
         * Creates the pool settings of a reader that still passes the removed switches.
         *
         * @param managed                ignored, the pool is always managed
         * @param preserveSpecialization ignored, specialisation is never traded away
         * @deprecated there is nothing left to configure per pool.
         */
        @Deprecated(forRemoval = true)
        public PoolSettings(final boolean managed, final boolean preserveSpecialization) {
            this();
        }

        /**
         * Reports that the pool is registered at L2.
         *
         * @return always {@code true}
         * @deprecated every specialised pool is managed.
         */
        @Deprecated(forRemoval = true)
        public boolean managed() {
            return true;
        }

        /**
         * Reports that the pool keeps its own threads.
         *
         * @return always {@code true}
         * @deprecated the invariant has no switch.
         */
        @Deprecated(forRemoval = true)
        public boolean preserveSpecialization() {
            return true;
        }

        /**
         * Returns the marker instance of a specialised pool.
         *
         * @return the default settings
         */
        public static PoolSettings defaults() {
            return new PoolSettings();
        }
    }

    /**
     * Metrics publishing switches.
     *
     * <p>Collection itself is unconditional: every registered pool and thread state is measured, and a
     * snapshot never fakes an unmeasured zero. What is left here is detail, not enablement.
     *
     * @param perPool   whether per pool counters and saturation are published
     * @param perThread whether per thread snapshots are published; disabling it removes the individual
     *                  thread list from snapshots but keeps pool totals
     */
    public record Metrics(boolean perPool, boolean perThread) {

        /**
         * Creates metrics settings of a reader that still passes the removed switch.
         *
         * @param enabled   ignored, collection is always on
         * @param perPool   whether per pool counters are published
         * @param perThread whether per thread snapshots are published
         * @deprecated collection has no switch.
         */
        @Deprecated(forRemoval = true)
        public Metrics(final boolean enabled, final boolean perPool, final boolean perThread) {
            this(perPool, perThread);
        }

        /**
         * Reports that metrics are collected.
         *
         * @return always {@code true}
         * @deprecated collection has no switch; {@link #perPool()} and {@link #perThread()} are detail.
         */
        @Deprecated(forRemoval = true)
        public boolean enabled() {
            return true;
        }

        /**
         * Returns the default metrics settings.
         *
         * @return per pool and per thread metrics published
         */
        public static Metrics defaults() {
            return new Metrics(true, true);
        }
    }
}
