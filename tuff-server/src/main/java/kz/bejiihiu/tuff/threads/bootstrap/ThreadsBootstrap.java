package kz.bejiihiu.tuff.threads.bootstrap;

import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.compute.bootstrap.ComputeUtmiAdapter;
import kz.bejiihiu.tuff.compute.config.ConfigProblem;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.ThreadSpec;
import kz.bejiihiu.tuff.threads.UnifiedThreadManager;
import kz.bejiihiu.tuff.threads.bridge.RegionThreads;
import kz.bejiihiu.tuff.threads.config.ThreadsConfig;
import kz.bejiihiu.tuff.threads.idle.MetricsIdleSource;
import kz.bejiihiu.tuff.threads.internal.runtime.DefaultThreadManagerFactory;
import kz.bejiihiu.tuff.threads.internal.spi.PoolProbe;
import kz.bejiihiu.tuff.threads.internal.spi.ThreadManagerRuntime;
import kz.bejiihiu.tuff.threads.kairos.KairosBudgetPort;
import kz.bejiihiu.tuff.threads.kairos.KairosGate;
import kz.bejiihiu.tuff.threads.kairos.KairosScheduler;
import kz.bejiihiu.tuff.threads.kairos.KairosServices;
import kz.bejiihiu.tuff.threads.kairos.KairosSnapshot;
import kz.bejiihiu.tuff.threads.kairos.KairosSupervisorSource;
import kz.bejiihiu.tuff.threads.kairos.KairosTuning;
import kz.bejiihiu.tuff.threads.observe.JfrTickObserver;
import kz.bejiihiu.tuff.threads.observe.TickObservers;
import kz.bejiihiu.tuff.threads.pressure.TickPressureMonitor;
import kz.bejiihiu.tuff.threads.pressure.TickPressureSnapshot;
import kz.bejiihiu.tuff.threads.probe.BackgroundPoolProbe;
import kz.bejiihiu.tuff.threads.probe.ChatPoolProbe;
import kz.bejiihiu.tuff.threads.probe.ChunkPoolProbe;
import kz.bejiihiu.tuff.threads.probe.NetworkPoolProbe;
import kz.bejiihiu.tuff.threads.probe.RegionPoolProbe;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * Owns the unified thread layer for the lifetime of one server process.
 *
 * <p>Two hooks drive it, both already exist in the server for the compute engine, so the thread layer
 * needs no patch of its own:
 * <ol>
 *     <li>{@link #start()} runs first, at the top of {@code ComputeBootstrap.start()}. The runtime is
 *     built from {@code thread-management} and started; starting it registers the canonical pools at
 *     their configured coverage. The region bridge is installed right after, before Folia constructs
 *     its region scheduler, so a managed region pool can wrap tick bodies while everything else in that
 *     scheduler stays Folia's. The region pool is then attached to a probe, because the manager cannot
 *     see threads it did not create, and the background refresher takes over every heavy read.</li>
 *     <li>{@link #stop()} runs last, at the bottom of {@code ComputeBootstrap.stop()}. The compute engine
 *     stops first, then the refresher is signalled and only then does the accounting layer go away.
 *     Nothing joins, sleeps or interrupts a blocking call, so the hooks are safe inside the shutdown
 *     window.</li>
 * </ol>
 *
 * <p>The layer always runs: there is no configuration that keeps the runtime from being created, and
 * no pool is left observed because a switch said so. The only way to get no runtime is a start that
 * failed, which the server survives.
 *
 * <p>Every hook is wrapped so a bad configuration or a failed runtime is logged instead of thrown. The
 * server must start and stop normally whatever this subsystem does.
 *
 * <p>The lifecycle is an instance so it can be driven more than once in a process, which is what the
 * startup and shutdown tests do; {@link #start()}, {@link #stop()} and {@link #status()} act on the one
 * instance bound to the server. {@link #shutdown()} leaves the instance reusable: a later start builds
 * a fresh runtime, so a stopped layer never turns a restart into a silent no-op.
 */
public final class ThreadsBootstrap {

    private static final Logger LOGGER = LogManager.getLogger("Tuff/Threads");

    /**
     * Bound on the wait for the stopped state.
     *
     * <p>{@code shutdown} is synchronous, so the wait returns at once; the bound only exists so a future
     * asynchronous step cannot turn this hook into a hidden sleep during shutdown.
     */
    private static final Duration AWAIT_CAP = Duration.ofSeconds(1L);

    private static final ThreadsBootstrap SERVER = new ThreadsBootstrap();

    private final Object lock = new Object();
    private volatile ThreadsStatus status = ThreadsStatus.notInitialised();
    private volatile @Nullable ThreadManagerRuntime runtime;
    private volatile @Nullable ThreadsSampler sampler;
    private volatile @Nullable TickPressureMonitor pressure;
    private volatile @Nullable ComputeUtmiAdapter computeAdapter;
    private volatile KairosServices kairosServices = KairosServices.none();
    private boolean started;

    /**
     * Creates a lifecycle with no runtime. The server uses the static facade, tests use this directly.
     */
    ThreadsBootstrap() {
    }

    /**
     * Reads the configuration and starts the thread layer.
     *
     * <p>Called once per process from the existing compute startup hook. A second call is a no-op.
     */
    public static void start() {
        SERVER.startWith(ThreadsConfig.serverWide());
    }

    /**
     * Stops the thread layer during server shutdown.
     *
     * <p>Called at the end of the existing compute stop hook, after the compute engine is down. The
     * refresher is signalled first, then the runtime closes its probes and sampler. Nothing here waits
     * for game work or joins a thread: this path runs inside the shutdown window.
     */
    public static void stop() {
        SERVER.shutdown();
    }

    /**
     * Returns what the bootstrap currently knows, including a fresh snapshot when the layer runs.
     *
     * <p>The snapshot is taken here rather than in the command so the report stays a pure function. The
     * call is cheap when the sampling interval has not elapsed and never blocks on a running pass.
     *
     * @return an immutable status, never {@code null}
     */
    public static ThreadsStatus status() {
        return SERVER.currentStatus();
    }

    /**
     * Starts the layer from a specific configuration.
     *
     * <p>Starting a layer that is already up - running or failed - is a no-op, so the
     * startup hook can be called more than once without building a second runtime. After
     * {@link #shutdown()} the instance is reusable: the next call builds a fresh runtime from the
     * file as it is on disk then.
     *
     * @param config configuration to read
     */
    void startWith(final ThreadsConfig config) {
        synchronized (this.lock) {
            if (this.started) {
                // legitimate when the hook runs twice, but an operator debugging a restart should be
                // able to tell "already started" apart from "never called"
                LOGGER.debug("Tuff thread management is already up ({}); ignoring the start request",
                    this.status.state());
                return;
            }
            this.started = true;
            // a fresh start never inherits a bridge from a previous lifecycle in the same process
            RegionThreads.clear();
            ThreadManagerRuntime created = null;
            try {
                final ThreadsConfig.ThreadsLoadResult result = config.load();
                // the region scheduler object already exists by the time this file is read, so the
                // fund limits have to travel from here to start()
                final ThreadManagementSettings.RegionExecution region = result.settings().regionExecution();
                final ThreadManagementSettings.RegionExecution.Kairos kairos = region.kairos();
                KairosGate.arm(new KairosTuning(
                    kairos.maxThreads(),
                    kairos.keepAliveSeconds() * 1000,
                    kairos.spawnRatePerSecond(),
                    1_000L
                ));
                // per-tick recording belongs to every scheduler, so it is armed here rather than by
                // the Kairos gate; a disabled recording means the tick path reads one volatile
                // reference and nothing else
                if (region.metricsJfr()) {
                    TickObservers.install(JfrTickObserver.INSTANCE);
                } else {
                    TickObservers.uninstall();
                }
                if (result.missingFile()) {
                    // the thread layer starts before the compute engine, which is what writes the template
                    LOGGER.info("Thread config: {} does not exist yet; using the observe-only defaults",
                        config.file());
                } else {
                    for (final ConfigProblem problem : result.problems()) {
                        LOGGER.warn("Thread config: {}", problem);
                    }
                }
                final ThreadManagementSettings settings = result.settings();
                created = new DefaultThreadManagerFactory().create(settings);
                created.start();
                // before Folia builds its region scheduler, so the factory sees the L2 spec and the
                // bridge can hand the tick bodies to the provider
                RegionThreads.install(created.manager());
                // the probe is attached after start, because start is what registers the pools; attaching
                // earlier would be rejected by the probe registry with "pool is not registered"
                created.attachProbe(new RegionPoolProbe());
                attachObservedPools(created);
                // every heavy read (region walk, thread table, probes) happens on this thread from now
                // on: the console command is itself on a region tick thread in Folia and must not do it
                final TickPressureMonitor createdPressure = pressureMonitor(settings, created);
                // publish each piece before the next thing that can throw: the catch below stops
                // whatever the fields hold, so a grab that is not published yet would run forever
                this.pressure = createdPressure;
                final ThreadsSampler createdSampler = ThreadsSampler.start(created, createdPressure);
                this.sampler = createdSampler;
                this.runtime = created;
                this.status = ThreadsStatus.running(settings);
                // the scheduler starts later than this hook, so the seams are published now: the fund
                // reads its ceiling from the controller and its supervisor thread from the service pool
                this.kairosServices = kairosServices(created);
                KairosGate.services(this.kairosServices);
                logStarted(created.manager());
            } catch (final Throwable ex) {
                this.runtime = null;
                RegionThreads.clear();
                TickObservers.uninstall();
                final ThreadsSampler partial = this.sampler;
                this.sampler = null;
                if (partial != null) {
                    partial.stop();
                }
                final TickPressureMonitor partialPressure = this.pressure;
                this.pressure = null;
                if (partialPressure != null) {
                    partialPressure.stop();
                }
                this.status = ThreadsStatus.failed();
                if (created != null) {
                    shutdownQuietly(created);
                }
                LOGGER.error("The Tuff thread layer failed to start; the server runs without it", ex);
            }
        }
    }

    /**
     * Stops the layer and forgets the runtime.
     *
     * <p>Leaves the instance ready for another start: the flag that makes a repeated start a no-op is
     * cleared here, together with the runtime and the status. Without that reset a started-then-stopped
     * bootstrap would quietly ignore every later start.
     */
    void shutdown() {
        synchronized (this.lock) {
            final ThreadManagerRuntime current = this.runtime;
            final ThreadsSampler currentSampler = this.sampler;
            final TickPressureMonitor currentPressure = this.pressure;
            final ThreadsStatus previous = this.status;
            this.runtime = null;
            this.sampler = null;
            this.pressure = null;
            this.computeAdapter = null;
            this.started = false;
            this.status = ThreadsStatus.notInitialised();
            // before the runtime stops: no new region body may be wrapped while the manager is going down
            RegionThreads.clear();
            KairosGate.disarm();
            TickObservers.uninstall();
            this.kairosServices = KairosServices.none();
            // flag + interrupt, no join: this runs in the window where the watchdog is still armed and
            // a blocking wait would look like a hung server. The thread is a daemon and exits on its own
            if (currentSampler != null) {
                currentSampler.stop();
            }
            if (currentPressure != null) {
                currentPressure.stop();
            }
            if (current == null) {
                // one line even when there is nothing to stop, otherwise an operator cannot tell the hook
                // ran at all (a failed start already logged its own reason)
                LOGGER.info("Tuff thread management is {}; nothing to stop",
                    previous.state().name().toLowerCase(Locale.ROOT).replace('_', ' '));
                return;
            }
            try {
                current.shutdown(Duration.ZERO);
                if (!current.awaitTermination(AWAIT_CAP)) {
                    LOGGER.warn("The Tuff thread layer did not report a stopped state within {} ms",
                        AWAIT_CAP.toMillis());
                }
                LOGGER.info("Tuff thread management stopped");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                LOGGER.warn("Interrupted while waiting for the Tuff thread layer to stop");
            } catch (final Throwable ex) {
                LOGGER.error("Failed to stop the Tuff thread layer", ex);
            }
        }
    }

    /**
     * Returns the compute adapter of the running thread layer, building it on first use.
     *
     * <p>The compute bootstrap asks this before it creates the engine: the adapter registers the
     * compute pools at their configured coverage and is what the engine then uses as its thread and
     * budget port. A thread layer that failed to start or already stopped answers {@code null}, which
     * is the signal for "keep the engine's own threads and budget".
     *
     * <p>The relief settings are passed in because the adapter owns the reserve tick pressure may not
     * take away: building it with the defaults would hold back a different number of cores than the
     * file asks for, and the documented floor {@code min-threads + reserved-cores} would be wrong.
     *
     * <p>Building the adapter is wrapped, because a broken registration must not take the engine down:
     * the answer is then {@code null} and the engine runs exactly as it did before.
     *
     * @param settings compute configuration the engine is about to run with
     * @param relief   region relief configuration that owns the protected reserve
     * @return the adapter, or {@code null} when the thread layer cannot serve the engine
     * @throws NullPointerException if an argument is {@code null}
     */
    public static @Nullable ComputeUtmiAdapter computeAdapter(
        final ComputeSettings settings,
        final RegionReliefSettings relief
    ) {
        return SERVER.adapterFor(settings, relief);
    }

    /**
     * Creates one daemon thread on the {@code service} pool for a server service that owns no pool.
     *
     * <p>Every thread this server starts has to be accounted: the registry knows a thread only if the
     * provider built it, and a thread nobody built shows up as "unknown" in {@code /tuff threads}
     * forever. A service that needs a timer of its own - bStats is the one today - takes its thread from
     * here instead of opening one by hand. The {@code service} pool is registered at L2 by the sampler,
     * so the provider accepts the thread and the registry accounts it under a pool that means exactly
     * this: short lived server services.
     *
     * <p>The thread is a daemon on purpose: a reporting timer that outlives the server would keep the
     * JVM alive, and nothing here may delay a shutdown.
     *
     * @param name    thread name the provider will number
     * @param body    the loop to run
     * @param handler receiver of an uncaught failure
     * @return the created thread, or {@code null} when no layer runs or it refused the thread
     * @throws NullPointerException if an argument is {@code null}
     */
    public static @Nullable Thread serviceThread(
        final String name,
        final Runnable body,
        final Thread.UncaughtExceptionHandler handler
    ) {
        return SERVER.serviceThreadFor(name, body, handler);
    }

    /**
     * Returns the current status from the cached sample.
     *
     * <p>This is the only read the command path does, and it is safe on any thread: Folia runs console
     * commands on the global region tick thread, so snapshotting here would put a region walk and a
     * thread enumeration inside a tick. The refresher owns those reads; this method only copies the
     * last published sample and stamps its age.
     *
     * @return an immutable status, never {@code null}
     */
    ThreadsStatus currentStatus() {
        final ThreadsStatus base = this.status;
        if (!base.isRunning()) {
            // Kairos runs on its own fund, not on this layer: a failed or not yet started layer must
            // not hide the scheduler that is actually ticking regions
            return base.withKairos(KairosScheduler.activeSnapshot());
        }
        final TickPressureSnapshot pressure = this.pressure == null ? null : this.pressure.snapshot();
        final KairosSnapshot kairos = KairosScheduler.activeSnapshot();
        final ThreadsSampler current = this.sampler;
        final ThreadsSampler.@Nullable Sample sample = current == null ? null : current.sample();
        if (sample == null) {
            return base.withPressure(pressure).withKairos(kairos);
        }
        return base.withSnapshot(sample.snapshot(), sample.unknownThreads(), sample.ageMillis())
            .withPressure(pressure)
            .withKairos(kairos);
    }

    /**
     * Builds the Kairos runtime seams from a running thread layer.
     *
     * <p>The budget answer is the controller's own ledger: usable cores plus the region threads the
     * ledger already deducted for this lane. Adding them back is what keeps the floor from being
     * subtracted twice; the reserve is already inside {@code usable} and is never removed here again.
     * The supervisor is created through the provider, under the {@code service} pool the sampler
     * registered at L2, so it is accounted like any other Tuff thread. The idle source is the same
     * layer's periodic metrics refresh; a scheduler without a thread layer gets none at all, which is
     * a runtime fact and not a mode.
     *
     * @param runtime running thread manager
     * @return the seams, never {@code null}
     */
    static KairosServices kairosServices(final ThreadManagerRuntime runtime) {
        final UnifiedThreadManager manager = runtime.manager();
        return new KairosServices(
            new UtmiBudgetPort(manager),
            new UtmiSupervisorSource(manager),
            new MetricsIdleSource(manager)
        );
    }

    /**
     * Returns the Kairos seams of the running layer.
     *
     * @return the seams, or {@link KairosServices#none()} when no layer runs
     */
    KairosServices kairosServices() {
        return this.kairosServices;
    }

    /**
     * Checks whether the region pool is registered on the running runtime, used by diagnostics and the
     * startup test.
     *
     * @return {@code true} when the runtime exists and the region pool has a spec
     */
    boolean regionPoolRegistered() {
        final ThreadManagerRuntime current = this.runtime;
        return current != null && current.manager().pools().contains(PoolId.REGION_EXECUTION);
    }

    /**
     * Builds (or returns) the compute adapter of the running runtime.
     *
     * @param settings compute configuration the engine is about to run with
     * @param relief   region relief configuration that owns the protected reserve
     * @return the adapter, or {@code null} when there is no running runtime or it refused the pools
     * @throws NullPointerException if an argument is {@code null}
     */
    @Nullable ComputeUtmiAdapter adapterFor(
        final ComputeSettings settings,
        final RegionReliefSettings relief
    ) {
        Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(relief, "relief");
        synchronized (this.lock) {
            final @Nullable ComputeUtmiAdapter existing = this.computeAdapter;
            if (existing != null) {
                return existing;
            }
            final ThreadManagerRuntime current = this.runtime;
            if (current == null) {
                return null;
            }
            try {
                final ComputeUtmiAdapter created = ComputeUtmiAdapter.attach(current, settings, this.pressure, relief);
                this.computeAdapter = created;
                final @Nullable TickPressureMonitor monitor = this.pressure;
                if (monitor != null && created.isManaged()) {
                    // only a managed pool can apply a reserve; an unmanaged adapter has nothing to size
                    monitor.bind(created.pressureSink());
                }
                return created;
            } catch (final Throwable ex) {
                LOGGER.error("Tuff compute cannot use the thread layer; the engine keeps its own threads and budget", ex);
                return null;
            }
        }
    }

    /**
     * Creates one daemon thread on the {@code service} pool of this lifecycle.
     *
     * <p>Same seam as {@link #serviceThread}, on the instance the tests drive.
     *
     * @param name    thread name the provider will number
     * @param body    the loop to run
     * @param handler receiver of an uncaught failure
     * @return the created thread, or {@code null} when no layer runs or it refused the thread
     */
    @Nullable Thread serviceThreadFor(
        final String name,
        final Runnable body,
        final Thread.UncaughtExceptionHandler handler
    ) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(handler, "handler");
        final ThreadManagerRuntime current = this.runtime;
        if (current == null) {
            return null;
        }
        try {
            return current.manager().threadFactory().newThread(
                ThreadSpec.of(PoolId.SERVICE, name, handler).withDaemon(true), body
            );
        } catch (final RuntimeException ex) {
            LOGGER.warn("The thread layer refused the service thread '{}'; it does not start", name, ex);
            return null;
        }
    }

    /**
     * Attaches a probe to every remaining observed pool.
     *
     * <p>Each probe is independent and optional: one that cannot be attached leaves its pool registered
     * and visible, just without numbers, while the rest of the layer keeps working. The region probe
     * stays on the startup path because tick health is the one reading the report must not lose.
     *
     * @param runtime running thread manager
     */
    private static void attachObservedPools(final ThreadManagerRuntime runtime) {
        attach(runtime, new NetworkPoolProbe());
        attach(runtime, ChunkPoolProbe.worker());
        attach(runtime, ChunkPoolProbe.io());
        attach(runtime, new ChatPoolProbe());
        attach(runtime, new BackgroundPoolProbe());
    }

    private static void attach(final ThreadManagerRuntime runtime, final PoolProbe probe) {
        try {
            runtime.attachProbe(probe);
        } catch (RuntimeException | LinkageError ex) {
            LOGGER.warn("Could not attach the {} pool probe; the pool stays registered without one", probe.pool(), ex);
        }
    }

    /**
     * Builds the tick pressure monitor.
     *
     * <p>One line at startup states the whole policy, so an operator does not have to reverse the
     * thresholds from the file to understand what the pool will do. The monitor runs for the life of
     * the runtime: there is no switch that keeps it from evaluating the sampler's passes.
     *
     * @param settings effective thread settings
     * @param runtime  running thread manager
     * @return the monitor, never {@code null}
     */
    private static TickPressureMonitor pressureMonitor(
        final ThreadManagementSettings settings,
        final ThreadManagerRuntime runtime
    ) {
        final ThreadManagementSettings.AsyncCompute.TickPressure policy = settings.tickPressure();
        LOGGER.info("Tuff compute pressure: a region below {} TPS (or {}% of regions lagging) yields up to "
                + "{} core(s) in steps of {}, released after {} calm sample(s) at {} TPS, cooldown {} s",
            policy.enterMinTps(), Math.round(policy.enterLagFraction() * 100.0d), policy.maxReserveCores(),
            policy.stepCores(), policy.exitWindows(), policy.exitMinTps(), policy.cooldownSeconds());
        return new TickPressureMonitor(policy, () -> runtime.manager().resources().usableCores());
    }

    /**
     * Budget port backed by the thread layer's controller.
     *
     * <p>The controller's {@code usableCores()} is already net of the deducted lanes and the reserve.
     * The region threads it deducted are added back because they are this very lane: without that, the
     * floor would be charged twice and the fund would lose headroom it actually owns. The number added
     * back is the ledger's resolved deduction, not the configured one - {@code -1} there means "ask the
     * region scheduler", so the file has no answer to add.
     *
     * @param manager running thread manager
     */
    private record UtmiBudgetPort(UnifiedThreadManager manager) implements KairosBudgetPort {

        @Override
        public int ceiling(final int floor) {
            final int usable = Math.max(1, this.manager.resources().usableCores());
            return Math.max(floor, usable + this.manager.resources().regionCores());
        }

        @Override
        public String describe() {
            return "utmi budget (usable cores plus the deducted region threads)";
        }
    }

    /**
     * Supervisor source that creates the thread through the thread layer's provider.
     *
     * <p>The sampler already registered {@code service} at L2, so the provider accepts the thread and
     * the registry accounts it. A refusal is logged once and the scheduler falls back to a plain daemon:
     * losing the supervisor would freeze the fund, which is worse than an unaccounted control thread.
     */
    private static final class UtmiSupervisorSource implements KairosSupervisorSource {

        private final UnifiedThreadManager manager;
        private final AtomicBoolean warned = new AtomicBoolean();

        private UtmiSupervisorSource(final UnifiedThreadManager manager) {
            this.manager = manager;
        }

        @Override
        public @Nullable Thread create(
            final String name,
            final Runnable body,
            final Thread.UncaughtExceptionHandler handler
        ) {
            try {
                return this.manager.threadFactory().newThread(ThreadSpec.of(PoolId.SERVICE, name, handler), body);
            } catch (final RuntimeException failure) {
                if (this.warned.compareAndSet(false, true)) {
                    LOGGER.warn("Kairos: the thread layer refused the supervisor thread; it stays a plain daemon",
                        failure);
                }
                return null;
            }
        }

        @Override
        public String describe() {
            return "the service pool refused the thread";
        }
    }

    private static void shutdownQuietly(final ThreadManagerRuntime runtime) {
        try {
            runtime.shutdown(Duration.ZERO);
            runtime.awaitTermination(AWAIT_CAP);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (final Throwable ex) {
            LOGGER.warn("Could not stop the partially started Tuff thread layer", ex);
        }
    }

    private static void logStarted(final UnifiedThreadManager manager) {
        final ThreadManagementSettings settings = manager.settings();
        LOGGER.info("Tuff thread management running: {} pool(s) registered",
            manager.pools().ids().size());
        LOGGER.info("Tuff thread management: region execution is at L2 (scheduler {}, threads {}); Folia still "
                + "creates and schedules its tick threads, the manager accounts their bodies. "
                + "thread-management.* changes take effect after a restart",
            settings.regionExecution().scheduler(),
            settings.regionExecution().threads() > 0
                ? Integer.toString(settings.regionExecution().threads())
                : "auto");
    }
}
