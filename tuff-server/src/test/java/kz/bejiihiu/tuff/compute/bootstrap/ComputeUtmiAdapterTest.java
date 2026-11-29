package kz.bejiihiu.tuff.compute.bootstrap;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeConsumer;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeRequest;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ComputeTask;
import kz.bejiihiu.tuff.compute.ComputeTaskHandle;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.compute.SchedulerMetrics;
import kz.bejiihiu.tuff.compute.internal.engine.impl.ComputeSchedulers;
import kz.bejiihiu.tuff.compute.internal.spi.ComputeAdmissionPort;
import kz.bejiihiu.tuff.compute.internal.spi.ComputeThreadFactoryPort;
import kz.bejiihiu.tuff.compute.internal.util.ComputeClock;
import kz.bejiihiu.tuff.threads.CoverageLevel;
import kz.bejiihiu.tuff.threads.DegradedReason;
import kz.bejiihiu.tuff.threads.Lease;
import kz.bejiihiu.tuff.threads.LeaseRequest;
import kz.bejiihiu.tuff.threads.LeaseTimeoutException;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.PoolKind;
import kz.bejiihiu.tuff.threads.PoolSnapshot;
import kz.bejiihiu.tuff.threads.PoolSpec;
import kz.bejiihiu.tuff.threads.RegionPoolMetrics;
import kz.bejiihiu.tuff.threads.ResourceBudget;
import kz.bejiihiu.tuff.threads.ResourceSnapshot;
import kz.bejiihiu.tuff.threads.SaturationReport;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.ThreadResourceController;
import kz.bejiihiu.tuff.threads.ThreadSnapshot;
import kz.bejiihiu.tuff.threads.internal.impl.controller.ResourceControllerImpl;
import kz.bejiihiu.tuff.threads.internal.impl.events.JfrThreadSink;
import kz.bejiihiu.tuff.threads.internal.impl.metrics.SystemMonotonicClock;
import kz.bejiihiu.tuff.threads.internal.runtime.DefaultThreadManagerFactory;
import kz.bejiihiu.tuff.threads.internal.spi.PoolObservation;
import kz.bejiihiu.tuff.threads.internal.spi.ThreadManagerRuntime;
import kz.bejiihiu.tuff.threads.internal.spi.TopologyView;
import kz.bejiihiu.tuff.threads.pressure.TickPressureMonitor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class ComputeUtmiAdapterTest {

    /**
     * Processor count every test that does not name its own topology runs with.
     *
     * <p>Never read the host here. CI once had four cores while the dev box had sixteen, and the pool
     * budget arithmetic (and the min-threads floor on top of it) came out differently, so the same test
     * was green locally and red on the runner. A fixed topology gives identical numbers whether the
     * machine has 2, 4, 8, 16 or 32 cores.
     */
    private static final int FIXED_CORES = 8;

    /**
     * Relief settings without a protected reserve, for tests that are about the budget arithmetic.
     *
     * <p>The production wiring always passes the configured relief section; a test that says nothing
     * about relief pins the reserve to zero explicitly instead of inheriting the default one core.
     */
    private static final RegionReliefSettings NO_RESERVE =
        new RegionReliefSettings(8, 0, RegionReliefSettings.defaultConsumerPolicy());

    private ThreadManagerRuntime runtime;
    private AsyncComputeScheduler engine;

    @AfterEach
    void stopEverything() {
        if (this.engine != null) {
            this.engine.shutdown(Duration.ZERO);
            try {
                this.engine.awaitTermination(Duration.ofSeconds(5L));
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            this.engine = null;
        }
        if (this.runtime != null) {
            this.runtime.shutdown(Duration.ZERO);
            this.runtime = null;
        }
    }

    @Test
    void theRemovedComputeSwitchCannotLeaveThePoolObserved() {
        final ThreadManagerRuntime started = this.startPassingTheRemovedSwitches();
        final ComputeSettings settings = ComputeSettings.defaults();
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(started, settings, null, NO_RESERVE);

        assertTrue(adapter.isManaged(), "the pool is managed whatever the retired key said");
        final PoolSpec compute = started.manager().pools().spec(PoolId.COMPUTE).orElseThrow();
        assertEquals(CoverageLevel.L4, compute.coverage(), "the engine always takes its threads from here");

        final String prefix = settings.workers().threadNamePrefix();
        final Thread thread = adapter.platform(prefix, true).newThread(() -> { });
        assertEquals(prefix + "-1", thread.getName(), "the operational name is the legacy one");
        assertTrue(thread.isDaemon());
        assertEquals(Optional.of(PoolId.COMPUTE), started.manager().poolOf(thread),
            "the provider creates the worker, so the layer accounts it");
        startAndJoin(thread);
    }

    @Test
    void aManagedLayerCreatesTheWorkersAndKeepsTheLegacyNames() {
        final ThreadManagerRuntime started = this.start();
        final ComputeSettings settings = ComputeSettings.defaults();
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(started, settings, null, NO_RESERVE);
        assertTrue(adapter.isManaged());

        final PoolSpec compute = started.manager().pools().spec(PoolId.COMPUTE).orElseThrow();
        assertEquals(CoverageLevel.L4, compute.coverage());
        assertEquals(settings.workers().minThreads(), compute.minThreads());
        // EDF cannot resize Folia's region pool, so an L2 region pool is honestly reported as a
        // scheduler limitation; what must never appear is a conflict about this pool's configuration
        assertTrue(started.manager().degradedReasons().contains(DegradedReason.SCHEDULER_LIMITATION),
            () -> "EDF with an L2 region pool is the honest state: " + started.manager().degradedReasons());
        assertFalse(started.manager().degradedReasons().contains(DegradedReason.CONFIG_CONFLICT),
            () -> "the compute pool is configured, not conflicting: " + started.manager().degradedReasons());

        final String prefix = settings.workers().threadNamePrefix();
        final Thread legacy = ComputeThreadFactoryPort.legacy().platform(prefix, true).newThread(() -> { });
        final Thread managed = adapter.platform(prefix, true).newThread(() -> { });

        assertEquals(legacy.getName(), managed.getName(), "the operational thread name must not change");
        assertEquals(prefix + "-1", managed.getName());
        assertEquals(Optional.of(PoolId.COMPUTE), started.manager().poolOf(managed), "the layer accounts the worker");
        startAndJoin(legacy);
        startAndJoin(managed);
        assertTrue(started.manager().poolOf(managed).isEmpty(), "a finished worker is unregistered");
    }

    @Test
    void aManagedThreadKeepsItsExactNameAndIsAccounted() {
        final ThreadManagerRuntime started = this.start();
        final ComputeSettings settings = ComputeSettings.defaults();
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(started, settings, null, NO_RESERVE);

        final String name = settings.workers().threadNamePrefix() + "-janitor";
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread thread = adapter.named(name, true).newThread(() -> {
            inside.countDown();
            await(release);
        });
        thread.start();
        assertTrue(await(inside), "the named thread must start");
        assertEquals(name, thread.getName(), "a service thread keeps its exact name");
        assertEquals(Optional.of(PoolId.COMPUTE), started.manager().poolOf(thread));
        release.countDown();
        join(thread);
    }

    @Test
    void theVirtualLaneIsAccountedThroughTheLayer() {
        final ThreadManagerRuntime started = this.start();
        final ComputeSettings settings = ComputeSettings.defaults();
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(started, settings, null, NO_RESERVE);

        final PoolSpec virtual = started.manager().pools().spec(PoolId.COMPUTE_VIRTUAL).orElseThrow();
        assertEquals(PoolKind.VIRTUAL, virtual.kind());
        assertEquals(CoverageLevel.L2, virtual.coverage(), "the lane's threads are accounted, its lane stays the engine's");
        assertEquals(settings.lanes().virtual().maxConcurrent(), virtual.maxThreads());

        final String name = settings.workers().threadNamePrefix() + "-virtual";
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread thread = adapter.virtual(name).newThread(() -> {
            inside.countDown();
            await(release);
        });
        assertTrue(thread.isVirtual());
        assertEquals(name + "-1", thread.getName(), "virtual threads keep the legacy numbering");
        thread.start();
        assertTrue(await(inside), "the virtual thread must start");
        assertEquals(Optional.of(PoolId.COMPUTE_VIRTUAL), started.manager().poolOf(thread));
        release.countDown();
        join(thread);
    }

    /**
     * The engine's budget is the ledger's number, floored only by {@code workers.min-threads}.
     *
     * <p>Two numbers that used to be asserted as one: the ledger capacity compute was given and what
     * the engine actually applies. They coincide above the floor, but on a small machine the ledger can
     * hand compute a single core while {@code min-threads} is two - the adapter keeps two workers
     * because the engine will not run fewer. That floor was the CI failure: a four core runner divided
     * two usable cores into one for the pump and one for compute, the test expected
     * {@code usable - 1 == 1} from the adapter, and got the floored {@code 2}. Both are correct, the
     * assertion was not.
     *
     * <p>The topology is a parameter, so this test proves the same arithmetic on 2, 4, 8, 16 and 32
     * cores instead of on whatever the runner happens to have.
     *
     * @param cores fixed processor count for this run
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 6, 8, 12, 16, 32, 64})
    void theBudgetIsTheControllersNumberWithoutASecondSubtraction(final int cores) {
        final ThreadManagerRuntime started = this.start(cores);
        final ComputeSettings settings = ComputeSettings.defaults();
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(started, settings, null, NO_RESERVE);

        final int usable = started.manager().resources().usableCores();
        final int capacity = started.manager().resources().budget(PoolId.COMPUTE).orElseThrow().cores();
        final int floor = settings.workers().minThreads();
        final String context = "fixed topology: cores=" + cores + ", usable=" + usable + ", capacity=" + capacity;

        final int applied = adapter.processors();
        assertEquals("utmi", adapter.source());
        // the compute pool and the virtual lane's pump share the remainder; nothing else is subtracted
        assertEquals(Math.max(0, usable - 1), capacity,
            "compute owns the ledger remainder after the one core pump: " + context);
        assertEquals(Math.max(floor, capacity), applied,
            "the applied budget is the ledger capacity, floored at min-threads: " + context);
        if (capacity >= floor) {
            assertEquals(capacity, applied, "no second subtraction above the floor: " + context);
        }
        // the same ledger without a manager answers the same number on the same topology: that is the
        // whole point of the standalone budget - one formula, two ways to reach it
        final int standalone = StandaloneThreadBudget.processors(
            settings, NO_RESERVE, ThreadManagementSettings.defaults(), cores, 0, 0, 0
        );
        assertEquals(standalone, applied, "the standalone ledger and the managed ledger agree: " + context);
    }

    @Test
    void aRefusedProviderFallsBackToTheLegacyFactory() {
        final ThreadManagerRuntime started = this.start();
        final ComputeSettings settings = ComputeSettings.defaults();
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(started, settings, null, NO_RESERVE);
        assertTrue(adapter.isManaged());

        // a stopped provider refuses both the factory and the wrapper; the engine must survive that
        started.shutdown(Duration.ZERO);
        this.runtime = null;

        final String prefix = settings.workers().threadNamePrefix();
        final Thread thread = adapter.platform(prefix, true).newThread(() -> { });
        assertEquals(prefix + "-1", thread.getName(), "the fallback keeps the legacy naming scheme");
        startAndJoin(thread);
    }

    @Test
    void theProbeReportsTheEnginesOwnNumbers() {
        final ThreadManagerRuntime started = this.start();
        final ComputeSettings settings = ComputeSettings.defaults();
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(started, settings, null, NO_RESERVE);
        this.engine = ComputeSchedulers.create(settings, ComputeClock.system(), adapter, adapter);
        this.engine.start();
        adapter.bind(this.engine);

        this.awaitMinimumWorkers();
        final SchedulerMetrics metrics = this.engine.metrics();
        final PoolObservation reading = adapter.platformProbe().observe();

        assertEquals(metrics.totalWorkers(), reading.aliveThreads());
        assertEquals(metrics.activeWorkers(), reading.activeThreads());
        assertEquals(metrics.idleWorkers(), reading.idleThreads());
        assertEquals(metrics.activeWorkers() + metrics.idleWorkers(), reading.aliveThreads(),
            "busy and idle must come from the worker bookkeeping, not from thread states");
        assertEquals(metrics.queuedTasks(), reading.queuedTasks());
        assertEquals(metrics.queueCapacity(), reading.queueCapacity());
        assertTrue(reading.aliveThreads() >= 1);
        assertFalse(reading.threads().isEmpty(), "the probe must list the workers it counted");
        for (final Thread thread : reading.threads()) {
            // workers and the engine's own metrics sampler are the platform pool; the lane threads are
            // filtered out by the scan. Anything else is a foreign thread and a real bug
            final String name = thread.getName();
            assertTrue(
                name.startsWith(settings.workers().threadNamePrefix())
                    || name.startsWith(ComputeSettings.METRICS_THREAD_PREFIX),
                () -> "a foreign thread leaked into the compute pool listing: " + name
            );
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {8, 16})
    void tickPressureNeverDropsBelowMinThreadsAndReportsTheAppliedBudget(final int cores) {
        final ThreadManagerRuntime started = this.start(cores);
        this.registerService(started);
        final TickPressureMonitor monitor = new TickPressureMonitor(
            pressurePolicy(), started.manager().resources()::usableCores
        );
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(
            started, ComputeSettings.defaults(), monitor, NO_RESERVE
        );
        monitor.bind(adapter.pressureSink());

        final int minThreads = ComputeSettings.defaults().workers().minThreads();
        final int poolBudget = started.manager().resources().budget(PoolId.COMPUTE).orElseThrow().cores();

        monitor.onSample(pass(calm()), 0L);
        assertEquals(Math.max(minThreads, poolBudget), monitor.snapshot().appliedBudget(),
            "without pressure the applied budget is the whole pool budget, floored at min-threads");

        for (int second = 1; second <= 20; second++) {
            monitor.onSample(pass(lagging()), TimeUnit.SECONDS.toNanos(second));
        }

        // the ceiling is whatever the pool can give without dropping below its own floor; the region
        // and chunk pools claim part of the ledger now, so this is computed, never assumed
        final int ceiling = Math.min(2, Math.max(0, poolBudget - minThreads));
        assertEquals(ceiling, monitor.snapshot().reserve(),
            "the reserve is capped by the floor the pool must keep");
        assertEquals(Math.max(minThreads, poolBudget - ceiling), monitor.snapshot().appliedBudget());
        assertEquals(monitor.snapshot().appliedBudget(), adapter.processors(),
            "one arithmetic: the report and the engine get the same number");
        assertTrue(adapter.processors() >= minThreads, "the pool never falls below its own min-threads");
        assertEquals(Math.max(minThreads, monitor.snapshot().poolBudget() - monitor.snapshot().reserve()),
            monitor.snapshot().appliedBudget(),
            "applied = max(min-threads, pool budget - reserve)");
    }

    @Test
    void theReliefReserveSurvivesTickPressure() {
        final ThreadManagerRuntime started = this.start(16);
        this.registerService(started);
        // a policy that would happily take every core the pool has: max reserve 16, two cores per step
        final TickPressureMonitor monitor = new TickPressureMonitor(
            pressurePolicyWithReserve(16), started.manager().resources()::usableCores
        );
        final RegionReliefSettings relief = new RegionReliefSettings(
            8, 1, RegionReliefSettings.defaultConsumerPolicy()
        );
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(
            started, ComputeSettings.defaults(), monitor, relief
        );
        monitor.bind(adapter.pressureSink());

        final int poolBudget = started.manager().resources().budget(PoolId.COMPUTE).orElseThrow().cores();
        assertEquals(1, adapter.reliefReserveCores());
        for (int second = 1; second <= 30; second++) {
            monitor.onSample(pass(lagging()), TimeUnit.SECONDS.toNanos(second));
        }

        final int minThreads = ComputeSettings.defaults().workers().minThreads();
        // the reserve is one worker, and automatic sizing needs one budget unit of headroom on top
        assertEquals(poolBudget - minThreads - 2, monitor.snapshot().reserve(),
            "pressure may take everything except the relief worker and its headroom");
        assertEquals(minThreads + 2, monitor.snapshot().appliedBudget(),
            "the pool keeps enough budget for min-threads plus the relief worker");
        assertEquals(minThreads + 2, adapter.processors(),
            "the budget the engine reads carries the same reservation");
        assertEquals(
            minThreads + 1,
            ComputeSettings.defaults().workers().resolveThreadCount(adapter.processors()),
            "the reserved core is a real worker, not just a budget unit"
        );
    }

    @Test
    void pressureThroughTheRealControllerKeepsTheReserveAtTheWorkerLevel() throws InterruptedException {
        final ThreadManagerRuntime started = this.start(16);
        this.registerService(started);
        final RegionReliefSettings relief = new RegionReliefSettings(
            8, 1, RegionReliefSettings.defaultConsumerPolicy()
        );
        final ComputeSettings settings = this.pressureTestSettings();
        final TickPressureMonitor monitor = new TickPressureMonitor(
            pressurePolicyWithReserve(16), started.manager().resources()::usableCores
        );
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(started, settings, monitor, relief);
        this.engine = ComputeSchedulers.create(settings, ComputeClock.system(), adapter, adapter, relief);
        this.engine.start();
        adapter.bind(this.engine);
        monitor.bind(adapter.pressureSink());

        final int poolBudget = started.manager().resources().budget(PoolId.COMPUTE).orElseThrow().cores();
        for (int second = 1; second <= 30; second++) {
            // the real TickPressureController inside the monitor decides, ramping to its ceiling
            monitor.onSample(pass(lagging()), TimeUnit.SECONDS.toNanos(second));
        }

        final int minThreads = settings.workers().minThreads();
        final int reserved = relief.reservedCores();
        assertEquals(poolBudget - minThreads - reserved - 1, monitor.snapshot().reserve(),
            "the controller ramps to the ceiling that excludes the relief reserve");
        assertEquals(minThreads + reserved + 1, adapter.processors(),
            "the sink hands the engine the budget that carries the reserve");
        assertEquals(adapter.processors(), monitor.snapshot().appliedBudget(),
            "the report and the applied budget are one arithmetic");

        final int expectedWorkers = settings.workers().resolveThreadCount(adapter.processors());
        assertEquals(minThreads + reserved, expectedWorkers,
            "the budget resolves to min-threads plus the reserved worker");
        // the pool was created from the full budget; the reserve has to survive the shrink, not just the
        // arithmetic, so wait until the surplus workers retired and pin the live count
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15L);
        while (this.engine.metrics().totalWorkers() > expectedWorkers && System.nanoTime() < deadline) {
            Thread.sleep(20L);
        }
        assertEquals(expectedWorkers, this.engine.metrics().totalWorkers(),
            "pressure at its maximum must not take the relief worker away");
    }

    @Test
    void theRemovedReliefSwitchCannotDropTheReserve() {
        final ThreadManagerRuntime started = this.start();
        this.registerService(started);
        final ThreadManagementSettings.AsyncCompute.TickPressure policy =
            new ThreadManagementSettings.AsyncCompute.TickPressure(true, 0.25d, 19.0d, 19.5d, 3, 2, 16, 2);
        final TickPressureMonitor monitor = new TickPressureMonitor(policy, started.manager().resources()::usableCores);
        // the retired off switch is passed as false on purpose: the reserve is a number, not a mode
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(
            started, ComputeSettings.defaults(), monitor, new RegionReliefSettings(
                false, 8, 5, RegionReliefSettings.defaultConsumerPolicy()
            )
        );
        monitor.bind(adapter.pressureSink());

        final int poolBudget = started.manager().resources().budget(PoolId.COMPUTE).orElseThrow().cores();
        for (int second = 1; second <= 30; second++) {
            monitor.onSample(pass(lagging()), TimeUnit.SECONDS.toNanos(second));
        }

        final int minThreads = ComputeSettings.defaults().workers().minThreads();
        assertEquals(5, adapter.reliefReserveCores(), "the configured reserve is always the effective one");
        assertEquals(minThreads + 5 + 1, adapter.processors(),
            "pressure keeps the five reserved cores and the headroom unit");
        assertEquals(Math.max(0, poolBudget - (minThreads + 6)), monitor.snapshot().reserve(),
            "the ceiling is the pool budget minus the floor the reserve creates");
    }

    @Test
    void theRemovedLaneSwitchCannotGiveTheLaneAway() {
        final ThreadManagerRuntime started = this.start(16);
        final ComputeSettings settings = withVirtualLane(ComputeSettings.defaults(), false);
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(started, settings, null, NO_RESERVE);

        assertTrue(adapter.isManaged());
        final PoolSpec virtual = started.manager().pools().spec(PoolId.COMPUTE_VIRTUAL).orElseThrow();
        assertEquals(CoverageLevel.L2, virtual.coverage(), "the lane's threads are accounted whatever was passed");
        assertEquals(1, virtual.budget().resolveCores(started.manager().resources().usableCores()),
            "the lane always declares its one pump thread");
        assertEquals(settings.lanes().virtual().maxConcurrent(), virtual.maxThreads(),
            "the retired switch cannot shrink the lane's permits");
    }

    @Test
    void aShedReachesTheEngineOnTheAdmissionDecisionThatCausedIt() throws InterruptedException {
        final ThreadManagerRuntime started = this.start(16);
        started.manager().pools().register(new PoolSpec(
            PoolId.NETWORK, PoolKind.NETWORK, "netty", "event loops", 1, -1, CoverageLevel.L3,
            ResourceBudget.fixed(1, 0)
        ));
        final ComputeSettings settings = ComputeSettings.defaults();
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(started, settings, null, NO_RESERVE);
        final RecordingEngine engine = new RecordingEngine(settings);
        adapter.bind(engine);

        final int capacity = started.manager().resources().budget(PoolId.COMPUTE).orElseThrow().cores();
        final int before = adapter.processors();
        assertEquals(capacity, before, "the pool budget is the engine budget while nothing is shed");
        assertTrue(engine.budgets().isEmpty(), "binding alone does not resize anything");

        final List<Lease> held = new ArrayList<>(capacity);
        for (int core = 0; core < capacity; core++) {
            held.add(started.manager().resources().acquire(
                LeaseRequest.immediate(PoolId.COMPUTE, System.nanoTime() + TimeUnit.MINUTES.toNanos(1L))
            ));
        }
        final Lease network = started.manager().resources().acquire(
            LeaseRequest.immediate(PoolId.NETWORK, System.nanoTime() + TimeUnit.MINUTES.toNanos(1L))
        );
        final Thread waiter = new Thread(() -> {
            try {
                started.manager().resources().acquire(new LeaseRequest(
                    PoolId.NETWORK,
                    System.nanoTime() + TimeUnit.MINUTES.toNanos(1L),
                    Duration.ofMinutes(1L)
                ));
            } catch (RuntimeException _) {
                // the test owns the outcome
            }
        }, "adapter-shed-waiter");
        waiter.setDaemon(true);
        waiter.start();
        this.awaitWaiting(started.manager().resources(), PoolId.NETWORK);

        assertThrows(
            LeaseTimeoutException.class,
            () -> started.manager().resources().acquire(LeaseRequest.immediate(
                PoolId.COMPUTE, System.nanoTime() + TimeUnit.MINUTES.toNanos(1L)
            )),
            "the pool is at its capacity"
        );

        assertEquals(List.of(before - 1), engine.budgets(),
            "the shed must reach the engine without waiting for the next pressure sample");
        assertEquals(before - 1, adapter.processors());

        ((ResourceControllerImpl) started.manager().resources()).close();
        waiter.join(5_000L);
        network.release();
        for (final Lease lease : held) {
            lease.release();
        }
    }

    @Test
    void theCapTheOperatorSetsIsEnforcedByTheAdapterWithoutTouchingPoolCapacity() {
        final ThreadManagerRuntime started = this.startWithMaxConcurrentTasks(1);
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(
            started, ComputeSettings.defaults(), null, NO_RESERVE
        );

        assertTrue(adapter.tryAcquire(), "the single permit is free");
        assertFalse(adapter.tryAcquire(), "the cap has to refuse the second task");
        assertEquals(0.0d, started.manager().resources().saturation(PoolId.COMPUTE).utilisation(),
            "admission must not consume the pool's own permits");

        adapter.release();
        assertTrue(adapter.tryAcquire(), "the released permit is available again");
    }

    @Test
    void aRefusedAdmissionIsRecordedAsTheLeaseTimeoutEvent(@TempDir final Path directory) throws IOException {
        final ThreadManagerRuntime started = this.startWithMaxConcurrentTasks(1);
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(
            started, ComputeSettings.defaults(), null, NO_RESERVE
        );
        try (Recording recording = new Recording()) {
            recording.enable("tuff.threads.LeaseTimeout");
            recording.start();
            assertTrue(adapter.tryAcquire());
            assertFalse(adapter.tryAcquire(), "the cap refuses the second task");

            recording.stop();
            final Path file = directory.resolve("admission.jfr");
            recording.dump(file);
            final List<RecordedEvent> events = new ArrayList<>();
            try (RecordingFile reader = new RecordingFile(file)) {
                while (reader.hasMoreEvents()) {
                    final RecordedEvent event = reader.readEvent();
                    if ("tuff.threads.LeaseTimeout".equals(event.getEventType().getName())) {
                        events.add(event);
                    }
                }
            }
            assertEquals(1, events.size(), "one refused admission, one timeout event");
            assertEquals(PoolId.COMPUTE.value(), events.getFirst().getString("poolId"));
        }
    }

    @Test
    void theDefaultNoCapLeavesAdmissionUnlimited() {
        final ThreadManagerRuntime started = this.start();
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(
            started, ComputeSettings.defaults(), null, NO_RESERVE
        );

        for (int task = 0; task < 64; task++) {
            assertTrue(adapter.tryAcquire(), "cap -1 means no cap, so every start is allowed");
        }
    }

    @Test
    void admissionForHandsTheEngineTheAdapterOnlyWhenItIsManaged() {
        final ThreadManagerRuntime started = this.start();
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(
            started, ComputeSettings.defaults(), null, NO_RESERVE
        );

        assertSame(adapter, ComputeBootstrap.admissionFor(adapter), "the engine must ask the live controller");
        final ComputeAdmissionPort fallback = ComputeBootstrap.admissionFor(null);
        assertTrue(fallback.tryAcquire(), "without a thread layer there is no authority to ask");
        assertTrue(fallback.tryAcquire(), "and no cap either");
    }

    @Test
    void theVirtualPumpIsAccountedOnceUnderTheVirtualPool() {
        final ThreadManagerRuntime started = this.start(8);
        final ComputeSettings settings = ComputeSettings.defaults();
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(started, settings, null, NO_RESERVE);
        this.engine = ComputeSchedulers.create(settings, ComputeClock.system(), adapter, adapter);
        this.engine.start();
        adapter.bind(this.engine);
        this.awaitMinimumWorkers();

        // the pump is registered when its wrapped body starts running, not when the Thread is created,
        // so reading the snapshot straight after start() is a race the busy CI runner loses
        final ResourceSnapshot snapshot = this.awaitSnapshotWith(started, "-virtual-pump");
        final List<ThreadSnapshot> pumps = snapshot.threads().stream()
            .filter(thread -> thread.name().contains("-virtual-pump"))
            .toList();

        assertEquals(1, pumps.size(), "one pump, accounted once: " + snapshot.threads());
        assertEquals(PoolId.COMPUTE_VIRTUAL, pumps.getFirst().pool(), "the pump belongs to the virtual pool");
        assertEquals(snapshot.threads().size(), snapshot.totalThreads(),
            "the header must agree with the published thread list");
    }

    private ThreadManagerRuntime start() {
        return this.start(FIXED_CORES);
    }

    /**
     * Starts a layer whose configuration still carries the retired compute switches.
     *
     * <p>Every switched component is passed {@code false}; the point of the test that uses this is
     * that the layer ignores them.
     *
     * @return the running runtime
     */
    private ThreadManagerRuntime startPassingTheRemovedSwitches() {
        this.runtime = new DefaultThreadManagerFactory(
            new SystemMonotonicClock(), topology(FIXED_CORES), new JfrThreadSink()
        ).create(settingsWithRemovedSwitches());
        this.runtime.start();
        return this.runtime;
    }

    private ThreadManagerRuntime start(final int cores) {
        this.runtime = new DefaultThreadManagerFactory(
            new SystemMonotonicClock(), topology(cores), new JfrThreadSink()
        ).create(ThreadManagementSettings.defaults());
        this.runtime.start();
        return this.runtime;
    }

    /**
     * Starts a layer with the global background cap set, the key behind the compute admission path.
     *
     * @param maxConcurrentTasks the cap, at least one
     * @return the running runtime
     */
    private ThreadManagerRuntime startWithMaxConcurrentTasks(final int maxConcurrentTasks) {
        final ThreadManagementSettings defaults = ThreadManagementSettings.defaults();
        this.runtime = new DefaultThreadManagerFactory(
            new SystemMonotonicClock(), topology(FIXED_CORES), new JfrThreadSink()
        ).create(new ThreadManagementSettings(
            new ThreadManagementSettings.Resources(defaults.resources().reserveCores(), maxConcurrentTasks),
            defaults.lifecycle(),
            defaults.regionExecution(),
            defaults.asyncCompute(),
            defaults.executionPools(),
            defaults.metrics()
        ));
        this.runtime.start();
        return this.runtime;
    }

    private static void registerService(final ThreadManagerRuntime runtime) {
        runtime.manager().pools().register(new PoolSpec(
            PoolId.SERVICE, PoolKind.SERVICE, "tuff", "service refresher", 1, -1, CoverageLevel.L2,
            ResourceBudget.fixed(1, 0)
        ));
    }

    private static TopologyView topology(final int cores) {
        return new TopologyView() {
            @Override
            public int availableProcessors() {
                return cores;
            }

            @Override
            public int totalCores() {
                return cores;
            }

            @Override
            public boolean numaAvailable() {
                return false;
            }

            @Override
            public int numaNodeCount() {
                return 1;
            }
        };
    }

    private static ComputeSettings withVirtualLane(final ComputeSettings base, final boolean enabled) {
        return new ComputeSettings(
            base.enabled(),
            base.workers(),
            base.queue(),
            base.scheduling(),
            base.consumers(),
            base.metrics(),
            base.adaptive(),
            enabled ? ComputeSettings.Lanes.defaults() : ComputeSettings.Lanes.withoutVirtual(),
            base.shutdownGracePeriod()
        );
    }

    private static ThreadManagementSettings.AsyncCompute.TickPressure pressurePolicy() {
        return new ThreadManagementSettings.AsyncCompute.TickPressure(
            0.25d, 19.0d, 19.5d, 3, 5, 2, 1
        );
    }

    /**
     * Pressure policy that can take many cores, two per decision.
     *
     * @param maxReserveCores configured ceiling for the reserve
     * @return the policy
     */
    private static ThreadManagementSettings.AsyncCompute.TickPressure pressurePolicyWithReserve(final int maxReserveCores) {
        return new ThreadManagementSettings.AsyncCompute.TickPressure(
            0.25d, 19.0d, 19.5d, 3, 2, maxReserveCores, 2
        );
    }

    /**
     * Settings whose idle workers retire quickly, so a shrink is observable inside a test.
     *
     * @return the settings
     */
    private static ComputeSettings pressureTestSettings() {
        final ComputeSettings defaults = ComputeSettings.defaults();
        return new ComputeSettings(
            true,
            new ComputeSettings.Workers(-1, 2, -1, Duration.ofMillis(150L), "Tuff Compute Pressure Test"),
            defaults.queue(),
            defaults.scheduling(),
            defaults.consumers(),
            defaults.metrics(),
            defaults.adaptive(),
            defaults.lanes(),
            Duration.ofSeconds(1L)
        );
    }

    private static RegionPoolMetrics lagging() {
        return new RegionPoolMetrics(4, 4.0d, 12.0d, 4.0d, 11.0d, 16.0d, 2, 0, 0, 16);
    }

    private static RegionPoolMetrics calm() {
        return new RegionPoolMetrics(4, 2.0d, 2.0d, 2.0d, 2.0d, 20.0d, 0, 0, 0, 16);
    }

    private static ResourceSnapshot pass(final RegionPoolMetrics regions) {
        final PoolSpec spec = PoolSpec.observeOnly(
            PoolId.REGION_EXECUTION, PoolKind.REGION_EXECUTION, "folia", "region tick execution"
        );
        final PoolSnapshot pool = new PoolSnapshot(
            spec, 4, 0, 0, 4, -1L, -1L, -1L, -1L, -1L, -1.0d,
            SaturationReport.unknown(PoolId.REGION_EXECUTION),
            List.of(DegradedReason.OBSERVE_ONLY),
            Optional.of(regions)
        );
        return new ResourceSnapshot(
            Instant.EPOCH, 10, 1, 4, 0, 4, 4, 0.0d, 0.0d, -1.0d, List.of(pool), List.of(),
            Set.of(DegradedReason.OBSERVE_ONLY)
        );
    }

    private void awaitWaiting(final ThreadResourceController controller, final PoolId pool) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
        while (System.nanoTime() < deadline) {
            if (controller.saturation(pool).queuedTasks() >= 1) {
                return;
            }
            Thread.yield();
        }
        fail("no request parked in pool '" + pool + "'");
    }

    private void awaitMinimumWorkers() {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
        while (System.nanoTime() < deadline) {
            if (this.engine.metrics().totalWorkers() >= this.engine.settings().workers().minThreads()) {
                return;
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("the engine did not spawn its minimum workers in time");
    }

    /**
     * Waits until the thread registry has published a thread whose name contains a fragment.
     *
     * <p>The registry accounts a thread when its wrapped body starts, which is after {@code start()}
     * returned and after the thread object exists. A busy runner can therefore take the snapshot
     * before the pump appears; waiting for it keeps the assertion about accounting instead of about
     * scheduling luck.
     *
     * @param started  running thread manager
     * @param fragment part of the thread name to wait for
     * @return the snapshot that contained the fragment, or the last one when the wait timed out
     */
    private ResourceSnapshot awaitSnapshotWith(final ThreadManagerRuntime started, final String fragment) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
        ResourceSnapshot last = started.manager().metrics().snapshot();
        while (System.nanoTime() < deadline) {
            last = started.manager().metrics().snapshot();
            if (last.threads().stream().anyMatch(thread -> thread.name().contains(fragment))) {
                return last;
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return last;
    }

    private static ThreadManagementSettings settingsWithRemovedSwitches() {
        return new ThreadManagementSettings(
            false,
            new ThreadManagementSettings.Resources(false, 1, -1, false),
            ThreadManagementSettings.Lifecycle.defaults(),
            ThreadManagementSettings.RegionExecution.defaults(),
            new ThreadManagementSettings.AsyncCompute(false, -1, ThreadManagementSettings.AsyncCompute.TickPressure.defaults()),
            new ThreadManagementSettings.Pools(
                ThreadManagementSettings.PoolSettings.defaults(),
                ThreadManagementSettings.PoolSettings.defaults(),
                new ThreadManagementSettings.PoolSettings(false, true)
            ),
            new ThreadManagementSettings.Metrics(false, false, false)
        );
    }

    private static void startAndJoin(final Thread thread) {
        thread.start();
        join(thread);
    }

    private static void join(final Thread thread) {
        try {
            thread.join(5_000L);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean await(final CountDownLatch latch) {
        try {
            return latch.await(5L, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Engine that only records the budgets the adapter applies.
     *
     * <p>The real engine resizes its gate to the minimum while idle, so its concurrency limit is not a
     * record of what was applied; this double records the calls themselves.
     */
    private static final class RecordingEngine implements AsyncComputeScheduler {

        private final List<Integer> budgets = new ArrayList<>();
        private final ComputeSettings settings;

        private RecordingEngine(final ComputeSettings settings) {
            this.settings = settings;
        }

        private List<Integer> budgets() {
            return List.copyOf(this.budgets);
        }

        @Override
        public void applyProcessorBudget(final int processors) {
            if (processors < 1) {
                throw new IllegalArgumentException("budget must be at least one, got " + processors);
            }
            this.budgets.add(processors);
        }

        @Override
        public ComputeSettings settings() {
            return this.settings;
        }

        @Override
        public SchedulerMetrics metrics() {
            throw new UnsupportedOperationException("the recording engine has no metrics");
        }

        @Override
        public SchedulerState state() {
            return SchedulerState.RUNNING;
        }

        @Override
        public void start() {
        }

        @Override
        public void shutdown() {
        }

        @Override
        public void shutdown(final Duration gracePeriod) {
        }

        @Override
        public boolean awaitTermination(final Duration timeout) {
            return true;
        }

        @Override
        public <T> CompletableFuture<T> submit(
            final ComputeTask<T> task
        ) {
            throw new UnsupportedOperationException("the recording engine accepts no work");
        }

        @Override
        public <T> CompletableFuture<T> submit(
            final ComputePriority priority,
            final ComputeTask<T> task
        ) {
            throw new UnsupportedOperationException("the recording engine accepts no work");
        }

        @Override
        public <T> CompletableFuture<T> submit(
            final String consumerId,
            final ComputeTaskType taskType,
            final ComputePriority priority,
            final ComputeTask<T> task
        ) {
            throw new UnsupportedOperationException("the recording engine accepts no work");
        }

        @Override
        public <T> ComputeTaskHandle<T> enqueue(
            final ComputeRequest<T> request
        ) {
            throw new UnsupportedOperationException("the recording engine accepts no work");
        }

        @Override
        public ComputeConsumer registerConsumer(
            final ComputeConsumer consumer
        ) {
            throw new UnsupportedOperationException("the recording engine has no consumers");
        }

        @Override
        public boolean unregisterConsumer(final String consumerId) {
            return false;
        }

        @Override
        public Optional<ComputeConsumer> consumer(final String consumerId) {
            return Optional.empty();
        }

        @Override
        public Set<String> consumerIds() {
            return Set.of();
        }

        @Override
        public void updateConsumerPolicy(
            final String consumerId,
            final ConsumerPolicy policy
        ) {
            throw new UnsupportedOperationException("the recording engine has no consumers");
        }
    }
}
