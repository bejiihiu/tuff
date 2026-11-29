package kz.bejiihiu.tuff.threads.internal.runtime;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import kz.bejiihiu.tuff.threads.CoverageLevel;
import kz.bejiihiu.tuff.threads.DegradedReason;
import kz.bejiihiu.tuff.threads.Lease;
import kz.bejiihiu.tuff.threads.LeaseRequest;
import kz.bejiihiu.tuff.threads.LeaseTimeoutException;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.PoolKind;
import kz.bejiihiu.tuff.threads.PoolSpec;
import kz.bejiihiu.tuff.threads.ResourceBudget;
import kz.bejiihiu.tuff.threads.ResourceSnapshot;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.ThreadSpec;
import kz.bejiihiu.tuff.threads.UnifiedThreadManager;
import kz.bejiihiu.tuff.threads.internal.impl.controller.ResourceControllerImpl;
import kz.bejiihiu.tuff.threads.internal.impl.metrics.ResourceMetricsImpl;
import kz.bejiihiu.tuff.threads.internal.spi.ThreadManagerRuntime;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers assembly, lifecycle and the honest reporting of coverage and degradation.
 */
class ThreadManagerRuntimeImplTest {

    private static final Thread.UncaughtExceptionHandler HANDLER = (thread, error) -> { };

    private final RuntimeFixtures.FakeClock clock = new RuntimeFixtures.FakeClock();
    private final RuntimeFixtures.FixedTopology topology = new RuntimeFixtures.FixedTopology(8);
    private final RuntimeFixtures.RecordingSink sink = new RuntimeFixtures.RecordingSink();
    private final List<String> stopSteps = new ArrayList<>();
    private final DefaultThreadManagerFactory factory =
        new DefaultThreadManagerFactory(this.clock, this.topology, this.sink, this.stopSteps::add);

    @Test
    void startsFromDefaultsWithTheCanonicalPoolSet() {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();

        assertEquals(UnifiedThreadManager.State.NEW, manager.state());
        assertTrue(manager.pools().ids().isEmpty());
        assertEquals(ThreadManagementSettings.defaults(), manager.settings());

        runtime.start();

        // no compute adapter is attached in this rig, so the managed compute pool reports the conflict;
        // that is the honest always-on state, not a disabled manager
        assertEquals(UnifiedThreadManager.State.DEGRADED, manager.state());
        assertEquals(
            Set.of(
                PoolId.REGION_EXECUTION,
                PoolId.COMPUTE,
                PoolId.COMPUTE_VIRTUAL,
                PoolId.CHUNK_WORKER,
                PoolId.CHUNK_IO,
                PoolId.NETWORK,
                PoolId.CHAT,
                PoolId.BACKGROUND,
                PoolId.SERVICE
            ),
            manager.pools().ids()
        );
        assertEquals(CoverageLevel.L2, manager.pools().spec(PoolId.REGION_EXECUTION).orElseThrow().coverage());
        assertEquals(CoverageLevel.L2, manager.pools().spec(PoolId.CHUNK_WORKER).orElseThrow().coverage());
        assertEquals(CoverageLevel.L2, manager.pools().spec(PoolId.NETWORK).orElseThrow().coverage());
        assertEquals(1, manager.pools().spec(PoolId.REGION_EXECUTION).orElseThrow().minThreads());
        assertNotNull(manager.resources());
        assertNotNull(manager.threadFactory());
        assertNotNull(manager.metrics());
        assertTrue(manager.resources().usableCores() >= 1);

        final ResourceSnapshot snapshot = this.sample(manager);
        assertEquals(9, snapshot.pools().size());
        assertEquals(0, snapshot.totalThreads());
        assertEquals(manager.resources().usableCores(), snapshot.usableCores(),
            "the manager snapshot must publish the controller's usable");
        assertEquals(manager.resources().budgetLedger(), snapshot.budgetLedger().orElseThrow(),
            "the command path gets the same printable ledger the controller uses");

        runtime.shutdown(Duration.ZERO);
    }

    @Test
    void aMeasuredCriticalPressureMovesTheManagerState() {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();
        runtime.start();
        // a critical lane whose guarantee cannot fit: the controller measures pressure without any
        // parked request, and the manager has to surface that same reason as its own state
        manager.pools().register(new PoolSpec(
            PoolId.NETWORK, PoolKind.NETWORK, "test", "event loops", 100, -1, CoverageLevel.L3,
            ResourceBudget.fixed(100, 0)
        ));

        assertEquals(UnifiedThreadManager.State.DEGRADED, manager.state());
        assertTrue(manager.degradedReasons().contains(DegradedReason.CRITICAL_POOL_PRESSURE));
        assertEquals(UnifiedThreadManager.State.DEGRADED, manager.state(),
            "state() and degradedReasons() must tell the same story");

        runtime.shutdown(Duration.ZERO);
    }

    @Test
    void startIsIdempotentAndCreatesNoThread() {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();

        runtime.start();
        runtime.start();

        assertEquals(UnifiedThreadManager.State.DEGRADED, manager.state(),
            "the rig has no compute adapter, so the managed compute pool reports its conflict");
        assertEquals(9, manager.pools().ids().size());
        assertEquals(0, this.sample(manager).totalThreads());
        assertEquals(0, this.sink.created().size());
        assertEquals(0, this.sink.terminated().size());

        runtime.shutdown(Duration.ZERO);
    }

    @Test
    void stopIsIdempotentAndBlocksEveryMutation() throws InterruptedException {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();
        runtime.start();

        runtime.shutdown(Duration.ofSeconds(1));
        assertEquals(UnifiedThreadManager.State.STOPPED, manager.state());

        runtime.shutdown(Duration.ofSeconds(1));
        assertTrue(runtime.awaitTermination(Duration.ZERO));
        assertThrows(IllegalStateException.class, runtime::start);
        assertThrows(
            IllegalStateException.class,
            () -> manager.resources().acquire(
                LeaseRequest.immediate(PoolId.COMPUTE, System.nanoTime() + 1_000_000_000L)
            )
        );
        assertThrows(
            IllegalStateException.class,
            () -> manager.threadFactory().newThread(
                ThreadSpec.of(PoolId.COMPUTE, "after-stop", HANDLER),
                () -> { }
            )
        );
        assertThrows(
            IllegalStateException.class,
            () -> manager.pools().register(PoolSpec.observeOnly(PoolId.SERVICE, PoolKind.SERVICE, "test", "late"))
        );
        assertTrue(manager.degradedReasons().contains(DegradedReason.NOT_RUNNING));
    }

    @Test
    void stopRunsTheComponentsInTheDocumentedOrder() {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        runtime.start();

        runtime.shutdown(Duration.ZERO);

        assertEquals(
            List.of("pools", "factory", "registry", "probes", "sampler", "controller"),
            this.stopSteps
        );
        runtime.shutdown(Duration.ZERO);
        assertEquals(6, this.stopSteps.size());
    }

    @Test
    void defaultsManageEveryPoolAndNameTheSchedulerLimitation() {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();
        runtime.start();

        final PoolSpec region = manager.pools().spec(PoolId.REGION_EXECUTION).orElseThrow();
        assertEquals(CoverageLevel.L2, region.coverage(), "region execution is always wrapped");
        assertEquals(1, region.minThreads());
        assertTrue(
            manager.degradedReasons().contains(DegradedReason.SCHEDULER_LIMITATION),
            "EDF cannot be resized, and the layer says so instead of pretending"
        );
        assertTrue(
            manager.pools().spec(PoolId.CHUNK_WORKER).orElseThrow().coverage().managesThreads(),
            "the chunk pool is managed with no switch to turn it off"
        );

        runtime.shutdown(Duration.ZERO);
    }

    @Test
    void everyPoolTheLayerManagesReportsCoverageInsteadOfObserveOnly() {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();
        runtime.start();

        for (final PoolId id : List.of(
            PoolId.REGION_EXECUTION, PoolId.CHUNK_WORKER, PoolId.CHUNK_IO, PoolId.NETWORK
        )) {
            final PoolSpec spec = manager.pools().spec(id).orElseThrow();
            assertEquals(CoverageLevel.L2, spec.coverage(), id + " is wrapped, not observed");
            assertEquals(1, spec.minThreads(), id + " owns at least one managed thread");
            assertFalse(
                manager.snapshot().pool(id).orElseThrow().degradedReasons()
                    .contains(DegradedReason.OBSERVE_ONLY),
                id + " must never be reported as observe only"
            );
        }

        // the compute placeholders are L1 only until the adapter registers them at L4: that is a gap
        // the manager names as a conflict, never as "observed only"
        for (final PoolId id : List.of(PoolId.COMPUTE, PoolId.COMPUTE_VIRTUAL)) {
            assertEquals(CoverageLevel.L1, manager.pools().spec(id).orElseThrow().coverage());
            assertFalse(
                manager.snapshot().pool(id).orElseThrow().degradedReasons()
                    .contains(DegradedReason.OBSERVE_ONLY),
                id + " is always managed, just not by this runtime yet"
            );
        }

        // the three pools Paper keeps entirely are the only honest observe-only entries
        for (final PoolId id : List.of(PoolId.CHAT, PoolId.BACKGROUND, PoolId.SERVICE)) {
            assertEquals(CoverageLevel.L1, manager.pools().spec(id).orElseThrow().coverage());
            assertTrue(
                manager.snapshot().pool(id).orElseThrow().degradedReasons()
                    .contains(DegradedReason.OBSERVE_ONLY),
                id + " is owned by Paper, not by the layer"
            );
        }

        runtime.shutdown(Duration.ZERO);
    }

    @Test
    void managementTheRuntimeCannotDeliverIsDegraded() {
        // no compute adapter is wired in this rig, so the L1 compute placeholder is the gap the
        // manager has to name; there is no switch that could hide it
        final ThreadManagerRuntime computeRuntime = this.factory.create(ThreadManagementSettings.defaults());
        computeRuntime.start();
        final UnifiedThreadManager computeManager = computeRuntime.manager();

        assertEquals(UnifiedThreadManager.State.DEGRADED, computeManager.state());
        assertTrue(computeManager.degradedReasons().contains(DegradedReason.CONFIG_CONFLICT));
        assertTrue(computeManager.snapshot().degradedReasons().contains(DegradedReason.CONFIG_CONFLICT));
        computeRuntime.shutdown(Duration.ZERO);
    }

    @Test
    void anEdfResizeLimitIsALimitationNotADegradation() {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();
        runtime.start();
        // close the only other gap this rig has: without a compute adapter the L1 placeholders report a
        // conflict, and that conflict - not the EDF limit - is what must keep the state honest
        final PoolSpec compute = new PoolSpec(
            PoolId.COMPUTE, PoolKind.COMPUTE, "test", "managed compute lane", 1, -1,
            CoverageLevel.L4, ResourceBudget.elastic(1.0d, 0)
        );
        manager.pools().register(compute);
        manager.pools().register(new PoolSpec(
            PoolId.COMPUTE_VIRTUAL, PoolKind.VIRTUAL, "test", "virtual lane", 1, -1,
            CoverageLevel.L4, ResourceBudget.elastic(1.0d, 0)
        ));

        final PoolSpec region = manager.pools().spec(PoolId.REGION_EXECUTION).orElseThrow();
        assertTrue(
            manager.degradedReasons().contains(DegradedReason.SCHEDULER_LIMITATION),
            "EDF cannot be resized, and the layer still says so instead of hiding it"
        );
        assertEquals(
            UnifiedThreadManager.State.RUNNING,
            manager.state(),
            "a resize limit is not a promise we broke, so it must not park the whole manager in DEGRADED"
        );
        assertTrue(
            manager.snapshot().degradedReasons().contains(DegradedReason.SCHEDULER_LIMITATION),
            "the reason stays visible in the snapshot an operator reads"
        );
        assertEquals(
            CoverageLevel.L2, region.coverage(),
            "the region pool is still reported at the depth the integration really has"
        );
        assertTrue(
            manager.snapshot().pool(PoolId.REGION_EXECUTION).orElseThrow().degradedReasons()
                .contains(DegradedReason.SCHEDULER_LIMITATION),
            "the per pool entry keeps the limitation too"
        );
        assertFalse(
            manager.snapshot().pool(PoolId.REGION_EXECUTION).orElseThrow().degradedReasons()
                .contains(DegradedReason.OBSERVE_ONLY),
            "the region pool is wrapped, never merely observed"
        );

        runtime.shutdown(Duration.ZERO);
    }

    @Test
    void leaseRunsEndToEndThroughTheManager() {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();
        runtime.start();

        final PoolId pool = PoolId.of("test-lease");
        manager.pools().register(new PoolSpec(
            pool,
            PoolKind.COMPUTE,
            "test",
            "lease test pool",
            1,
            1,
            CoverageLevel.L3,
            ResourceBudget.fixed(1, 0)
        ));

        assertEquals(1, manager.resources().budget(pool).orElseThrow().cores());

        final Lease first = manager.resources().acquire(
            LeaseRequest.immediate(pool, System.nanoTime() + 1_000_000_000L)
        );
        assertFalse(first.isReleased());
        assertThrows(
            LeaseTimeoutException.class,
            () -> manager.resources().acquire(
                LeaseRequest.immediate(pool, System.nanoTime() + 1_000_000_000L)
            )
        );
        first.release();
        first.release();

        final Lease second = manager.resources().acquire(
            LeaseRequest.immediate(pool, System.nanoTime() + 1_000_000_000L)
        );
        second.release();
        assertTrue(second.isReleased());

        runtime.shutdown(Duration.ZERO);
    }

    @Test
    void leaseWaitIsVisibleThroughTheWiredController() throws InterruptedException {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();
        runtime.start();

        final PoolId pool = PoolId.of("test-wait");
        manager.pools().register(new PoolSpec(
            pool,
            PoolKind.COMPUTE,
            "test",
            "lease wait pool",
            1,
            1,
            CoverageLevel.L3,
            ResourceBudget.fixed(1, 0)
        ));
        final Lease held = manager.resources().acquire(
            LeaseRequest.immediate(pool, System.nanoTime() + 60_000_000_000L)
        );

        final AtomicReference<Lease> granted = new AtomicReference<>();
        final CountDownLatch acquired = new CountDownLatch(1);
        final Thread waiter = new Thread(() -> {
            granted.set(manager.resources().acquire(new LeaseRequest(
                pool,
                System.nanoTime() + 60_000_000_000L,
                Duration.ofSeconds(30)
            )));
            acquired.countDown();
        }, "utmi-lease-waiter");
        waiter.setDaemon(true);
        waiter.start();

        final ResourceControllerImpl controller = (ResourceControllerImpl) manager.resources();
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (controller.waiting(pool) == 0 && System.nanoTime() < deadline) {
            Thread.sleep(1L);
        }
        assertEquals(1, controller.waiting(pool));

        this.clock.advance(Duration.ofMillis(500));
        final ResourceSnapshot snapshot = ((ResourceMetricsImpl) manager.metrics()).sampler().sampleNow();
        assertEquals(500_000_000L, snapshot.pool(pool).orElseThrow().saturation().longestWaitNanos());

        held.release();
        assertTrue(acquired.await(5, TimeUnit.SECONDS));
        assertNotNull(granted.get());
        granted.get().release();
        waiter.join(5_000L);

        runtime.shutdown(Duration.ZERO);
    }

    @Test
    void createdThreadsAreAccountedAndLeaveNothingBehind() throws InterruptedException {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();
        runtime.start();

        final PoolId pool = PoolId.of("test-accounted");
        manager.pools().register(new PoolSpec(
            pool,
            PoolKind.COMPUTE,
            "test",
            "accounted pool",
            1,
            -1,
            CoverageLevel.L2,
            ResourceBudget.elastic(1.0d, 0)
        ));
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread thread = manager.threadFactory().newThread(
            ThreadSpec.of(pool, "utmi-accounted-thread", HANDLER),
            () -> {
                started.countDown();
                await(release);
            }
        );
        thread.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));

        assertEquals(Optional.of(pool), manager.poolOf(thread));
        final ResourceSnapshot running = this.sample(manager);
        assertEquals(1, running.totalThreads());
        assertEquals(pool, running.threads().getFirst().pool());

        release.countDown();
        thread.join(5_000L);
        assertFalse(thread.isAlive());
        assertTrue(manager.poolOf(thread).isEmpty());
        assertEquals(0, this.sample(manager).totalThreads());

        runtime.shutdown(Duration.ZERO);
        assertFalse(threadExists("utmi-accounted-thread"));
    }

    @Test
    void factoryRefusesPoolsItMayNotCreateThreadsFor() {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();
        runtime.start();

        final PoolId unregistered = PoolId.of("never-registered");
        assertThrows(
            IllegalArgumentException.class,
            () -> manager.pools().register(new PoolSpec(
                unregistered,
                PoolKind.COMPUTE,
                "test",
                "l0 pool",
                0,
                -1,
                CoverageLevel.L0,
                ResourceBudget.defaults()
            ))
        );
        assertThrows(
            IllegalStateException.class,
            () -> manager.threadFactory().newThread(
                ThreadSpec.of(unregistered, "l0-thread", HANDLER),
                () -> { }
            )
        );
        // every shipped pool is managed now, so the "threads are not mine to create" case has to be
        // built: an observed-only pool is still a legal registration, and the factory must refuse it
        final PoolId observed = PoolId.of("observed-only");
        manager.pools().register(new PoolSpec(
            observed,
            PoolKind.CHUNK,
            "test",
            "observed pool",
            0,
            -1,
            CoverageLevel.L1,
            ResourceBudget.defaults()
        ));
        assertThrows(
            IllegalStateException.class,
            () -> manager.threadFactory().newThread(
                ThreadSpec.of(observed, "l1-thread", HANDLER),
                () -> { }
            )
        );
        assertThrows(
            IllegalStateException.class,
            () -> manager.threadFactory().wrap(
                ThreadSpec.of(observed, "l1-wrap", HANDLER),
                () -> { }
            )
        );

        final PoolId virtual = PoolId.of("test-virtual");
        manager.pools().register(new PoolSpec(
            virtual,
            PoolKind.VIRTUAL,
            "test",
            "virtual lane",
            1,
            -1,
            CoverageLevel.L2,
            ResourceBudget.elastic(1.0d, 0)
        ));
        assertThrows(
            IllegalStateException.class,
            () -> manager.threadFactory().newThread(ThreadSpec.of(virtual, "vt-thread", HANDLER), () -> { })
        );

        runtime.shutdown(Duration.ZERO);
    }

    @Test
    void stoppedManagerKeepsItsLastKnownSnapshot() throws InterruptedException {
        final ThreadManagerRuntime runtime = this.factory.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();
        runtime.start();

        final PoolId pool = PoolId.of("test-last");
        manager.pools().register(new PoolSpec(
            pool,
            PoolKind.COMPUTE,
            "test",
            "last values pool",
            1,
            -1,
            CoverageLevel.L2,
            ResourceBudget.elastic(1.0d, 0)
        ));
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread thread = manager.threadFactory().newThread(
            ThreadSpec.of(pool, "utmi-last-thread", HANDLER),
            () -> {
                started.countDown();
                await(release);
            }
        );
        thread.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals(1, this.sample(manager).totalThreads());

        runtime.shutdown(Duration.ofSeconds(1));

        assertEquals(UnifiedThreadManager.State.STOPPED, manager.state());
        final ResourceSnapshot last = manager.snapshot();
        assertEquals(1, last.totalThreads());
        assertTrue(last.degradedReasons().contains(DegradedReason.NOT_RUNNING));

        release.countDown();
        thread.join(5_000L);
    }

    @Test
    void aLedgerWithNoHeadroomDegradesTheManager() {
        final DefaultThreadManagerFactory small = new DefaultThreadManagerFactory(
            this.clock, new RuntimeFixtures.FixedTopology(1), this.sink, this.stopSteps::add
        );
        final ThreadManagerRuntime runtime = small.create(ThreadManagementSettings.defaults());
        final UnifiedThreadManager manager = runtime.manager();
        runtime.start();

        assertTrue(
            manager.degradedReasons().contains(DegradedReason.BUDGET_EXHAUSTED),
            "one core cannot pay the reserve, so the ledger has to say it"
        );
        assertEquals(
            UnifiedThreadManager.State.DEGRADED,
            manager.state(),
            "a broken budget promise is a reason, so the state must follow the snapshot"
        );

        runtime.shutdown(Duration.ZERO);
    }

    @Test
    void theReasonsNothingProducesCannotBeNamedAgain() {
        for (final String dead : List.of(
            "TOPOLOGY_UNKNOWN", "THREAD_CREATION_FAILED", "POOL_UNRESPONSIVE", "NUMA_UNAVAILABLE"
        )) {
            assertThrows(
                IllegalArgumentException.class,
                () -> DegradedReason.valueOf(dead),
                dead + " had no producer and must not come back without one"
            );
        }
    }

    private ResourceSnapshot sample(final UnifiedThreadManager manager) {
        return ((ResourceMetricsImpl) manager.metrics()).sampler().sampleNow();
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean threadExists(final String namePrefix) {
        ThreadGroup root = Thread.currentThread().getThreadGroup();
        while (root.getParent() != null) {
            root = root.getParent();
        }
        final Thread[] buffer = new Thread[root.activeCount() + 16];
        final int count = root.enumerate(buffer, true);
        for (int index = 0; index < count; index++) {
            if (buffer[index].getName().startsWith(namePrefix)) {
                return true;
            }
        }
        return false;
    }
}
