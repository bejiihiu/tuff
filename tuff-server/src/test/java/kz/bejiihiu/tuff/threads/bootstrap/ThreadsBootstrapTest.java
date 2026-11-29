package kz.bejiihiu.tuff.threads.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.compute.bootstrap.ComputeUtmiAdapter;
import kz.bejiihiu.tuff.threads.CoverageLevel;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.PoolSnapshot;
import kz.bejiihiu.tuff.threads.ResourceSnapshot;
import kz.bejiihiu.tuff.threads.ThreadSnapshot;
import kz.bejiihiu.tuff.threads.bridge.RegionThreads;
import kz.bejiihiu.tuff.threads.config.ThreadsConfig;
import kz.bejiihiu.tuff.threads.kairos.KairosServices;
import kz.bejiihiu.tuff.threads.pressure.TickPressureController;
import kz.bejiihiu.tuff.threads.pressure.TickPressureSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class ThreadsBootstrapTest {

    @TempDir
    Path directory;

    @Test
    void everyCanonicalPoolIsRegisteredOnAStart() throws IOException {
        final Path file = this.write("""
            thread-management:
              enabled: true
            """);
        final ThreadsBootstrap bootstrap = new ThreadsBootstrap();

        bootstrap.startWith(new ThreadsConfig(file));

        final ThreadsStatus status = bootstrap.currentStatus();
        assertEquals(ThreadsStatus.State.RUNNING, status.state());
        assertTrue(bootstrap.regionPoolRegistered(), "the region pool must be registered by the runtime");
        final ResourceSnapshot snapshot = status.snapshot();
        assertNotNull(snapshot, "a running layer must produce a snapshot");
        final PoolSnapshot region = snapshot.pool(PoolId.REGION_EXECUTION).orElseThrow();
        assertEquals(CoverageLevel.L2, region.coverage(), "region bodies are always accounted");
        assertEquals(1, region.spec().minThreads(), "an L2 pool needs a positive floor");
        final PoolSnapshot service = snapshot.pool(PoolId.SERVICE).orElseThrow();
        assertEquals(CoverageLevel.L2, service.coverage(), "the refresher needs an L2 pool to exist in");
        assertTrue(service.aliveThreads() >= 1, "the refresher is accounted to the service pool");
        assertTrue(status.sampleAgeMillis() >= 0L, "the first pass runs before start returns");

        bootstrap.shutdown();
        assertEquals(ThreadsStatus.State.NOT_INITIALISED, bootstrap.currentStatus().state());
        assertFalse(bootstrap.regionPoolRegistered());
    }

    @Test
    void theRemovedSwitchCannotKeepTheLayerFromStarting() throws IOException {
        final Path file = this.write("""
            thread-management:
              enabled: false
            """);
        final ThreadsBootstrap bootstrap = new ThreadsBootstrap();

        bootstrap.startWith(new ThreadsConfig(file));

        final ThreadsStatus status = bootstrap.currentStatus();
        assertEquals(ThreadsStatus.State.RUNNING, status.state(),
            "there is no configuration that keeps the runtime from being created");
        assertNotNull(status.snapshot(), "a running layer publishes a snapshot");
        assertTrue(bootstrap.regionPoolRegistered(), "the pools are registered whatever the retired key said");

        bootstrap.shutdown();
        assertEquals(ThreadsStatus.State.NOT_INITIALISED, bootstrap.currentStatus().state());
    }

    @Test
    void aSecondStartIsANoOp() throws IOException {
        final Path file = this.write("""
            thread-management:
              enabled: true
            """);
        final ThreadsBootstrap bootstrap = new ThreadsBootstrap();
        final ThreadsConfig config = new ThreadsConfig(file);

        bootstrap.startWith(config);
        bootstrap.startWith(config);

        assertEquals(ThreadsStatus.State.RUNNING, bootstrap.currentStatus().state());
        bootstrap.shutdown();
    }

    @Test
    void aLayerCanBeStartedAgainAfterItWasStopped() throws IOException {
        final Path file = this.write("""
            thread-management:
              enabled: true
            """);
        final ThreadsBootstrap bootstrap = new ThreadsBootstrap();
        final ThreadsConfig config = new ThreadsConfig(file);

        bootstrap.startWith(config);
        assertEquals(ThreadsStatus.State.RUNNING, bootstrap.currentStatus().state());
        assertNotNull(bootstrap.adapterFor(ComputeSettings.defaults(), RegionReliefSettings.defaults()), "the first start serves the engine");

        bootstrap.shutdown();
        assertEquals(ThreadsStatus.State.NOT_INITIALISED, bootstrap.currentStatus().state());
        assertFalse(bootstrap.regionPoolRegistered(), "a stopped layer must not keep its pools");
        assertNull(bootstrap.adapterFor(ComputeSettings.defaults(), RegionReliefSettings.defaults()), "a stopped layer has no adapter");

        bootstrap.startWith(config);

        assertEquals(ThreadsStatus.State.RUNNING, bootstrap.currentStatus().state(),
            "a start after stop must build a new runtime instead of quietly doing nothing");
        assertTrue(bootstrap.regionPoolRegistered(), "the second start registers the pools again");
        assertNotNull(bootstrap.adapterFor(ComputeSettings.defaults(), RegionReliefSettings.defaults()), "the second start serves the engine again");
        bootstrap.shutdown();
        assertEquals(ThreadsStatus.State.NOT_INITIALISED, bootstrap.currentStatus().state());
    }

    @Test
    void aMissingConfigurationStillStartsWithTheDefaults() {
        final ThreadsBootstrap bootstrap = new ThreadsBootstrap();

        bootstrap.startWith(new ThreadsConfig(this.directory.resolve("absent.yml")));

        assertEquals(ThreadsStatus.State.RUNNING, bootstrap.currentStatus().state());
        assertTrue(bootstrap.regionPoolRegistered());
        bootstrap.shutdown();
    }

    @Test
    void theRegionBodyIsWrappedFromTheFirstThread() throws IOException {
        final ThreadsBootstrap bootstrap = new ThreadsBootstrap();
        bootstrap.startWith(new ThreadsConfig(this.write("""
            thread-management:
              enabled: true
            """)));

        final PoolSnapshot region = bootstrap.currentStatus().snapshot()
            .pool(PoolId.REGION_EXECUTION).orElseThrow();
        assertEquals(CoverageLevel.L2, region.coverage(), "a managed region pool is L2, not L3");
        assertEquals(1, region.spec().minThreads(), "an L2 pool needs a positive floor");

        final Runnable body = () -> { };
        assertNotSame(body, RegionThreads.wrapBody(body),
            "the region body is accounted from the first thread Folia's factory creates");

        bootstrap.shutdown();
        assertSame(body, RegionThreads.wrapBody(body),
            "after stop nothing may be wrapped, including bodies created during shutdown");
    }

    @Test
    void theComputeAdapterAlwaysManagesTheComputePool() throws IOException {
        final ThreadsBootstrap bootstrap = new ThreadsBootstrap();
        bootstrap.startWith(new ThreadsConfig(this.write("""
            thread-management:
              enabled: true
            """)));

        final ComputeUtmiAdapter adapter = bootstrap.adapterFor(
            ComputeSettings.defaults(), RegionReliefSettings.defaults()
        );
        assertNotNull(adapter, "a running layer must serve the engine");
        assertTrue(adapter.isManaged(), "the pool is managed with no switch involved");
        assertEquals("utmi", adapter.source());
        // the command reads the cached sample, so a registration made after the last pass becomes
        // visible on the next one (at most a second later)
        assertEquals(CoverageLevel.L4, awaitCoverage(bootstrap, PoolId.COMPUTE, CoverageLevel.L4));
        final PoolSnapshot compute = bootstrap.currentStatus().snapshot().pool(PoolId.COMPUTE).orElseThrow();
        assertEquals(ComputeSettings.defaults().workers().minThreads(), compute.spec().minThreads());
        bootstrap.shutdown();
    }

    /**
     * The production wiring hands the adapter the configured relief section, not the defaults.
     *
     * <p>{@code ComputeBootstrap.startEngine} reads {@code config.reliefSettings()} and passes it here
     * before the engine exists, so this is the exact call the server makes. The assertion that matters
     * is the difference from {@link RegionReliefSettings#defaults()}: a reserve of three has to turn
     * into a floor of {@code min-threads + 3 + 1}, which the default one never would.
     */
    @Test
    void theConfiguredReliefReserveReachesTheAdapterThroughTheProductionPath() throws IOException {
        final ThreadsBootstrap bootstrap = new ThreadsBootstrap();
        bootstrap.startWith(new ThreadsConfig(this.write("""
            thread-management:
              enabled: true
            """)));
        final RegionReliefSettings relief = new RegionReliefSettings(
            4, 3, RegionReliefSettings.defaultConsumerPolicy()
        );

        final ComputeUtmiAdapter adapter = bootstrap.adapterFor(ComputeSettings.defaults(), relief);

        assertNotNull(adapter, "a running layer must serve the engine");
        assertTrue(adapter.isManaged());
        assertEquals(3, adapter.reliefReserveCores(), "the configured reserve, not RegionReliefSettings.defaults()");
        final int minThreads = ComputeSettings.defaults().workers().minThreads();
        assertEquals(minThreads + 4, adapter.pressureSink().minBudget(),
            "the floor is min-threads plus the reserved cores plus the headroom unit");
        assertTrue(adapter.processors() >= minThreads + 4,
            "no pressure decision may take the reserved cores away: " + adapter.processors());
        bootstrap.shutdown();
    }

    /**
     * Waits for the cached sample to show a pool at the expected coverage.
     *
     * <p>The command path never samples, so a registration done after the last pass is visible only on
     * the next one. Polling is the honest way for a test to wait for that instead of reaching into the
     * refresher.
     *
     * @param bootstrap running layer
     * @param pool      pool to watch
     * @param expected  coverage the test is waiting for
     * @return the last observed coverage
     */
    private static CoverageLevel awaitCoverage(
        final ThreadsBootstrap bootstrap,
        final PoolId pool,
        final CoverageLevel expected
    ) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        CoverageLevel seen = null;
        while (System.nanoTime() < deadline) {
            final ResourceSnapshot snapshot = bootstrap.currentStatus().snapshot();
            if (snapshot != null) {
                final PoolSnapshot current = snapshot.pool(pool).orElse(null);
                if (current != null) {
                    seen = current.coverage();
                    if (seen == expected) {
                        return seen;
                    }
                }
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return seen;
            }
        }
        return seen;
    }

    @Test
    void thePressureMonitorFollowsEverySamplerPass() throws IOException {
        final ThreadsBootstrap bootstrap = new ThreadsBootstrap();
        bootstrap.startWith(new ThreadsConfig(this.write("""
            thread-management:
              enabled: true
            """)));

        // the first pass runs inside startWith, on the calling thread, so the decision is already
        // published when the hook returns; without a region probe here it is the honest
        // "could not read the regions" answer, not a missing monitor
        final TickPressureSnapshot pressure = bootstrap.currentStatus().pressure();
        assertNotNull(pressure, "the tick pressure monitor exists and evaluated the first pass");
        assertTrue(pressure.enabled(), "the policy has no off switch");
        assertEquals(TickPressureController.Reason.SIGNAL_UNAVAILABLE, pressure.reason(),
            "no region metrics exist in this process, which is not the same as a disabled policy");
        assertEquals(0, pressure.reserve(), "nothing is yielded without a reason to");
        bootstrap.shutdown();
    }

    @Test
    void threadsListedByAProbeAreNotReportedAsUnknown() {
        final ResourceSnapshot snapshot = new ResourceSnapshot(
            Instant.EPOCH, 1, 0, 1, 1, 0, 1, 0.0d, 0.0d, -1.0d,
            List.of(),
            List.of(new ThreadSnapshot(7L, "Folia Region Scheduler Thread #1", PoolId.REGION_EXECUTION,
                Thread.State.RUNNABLE, false, Thread.NORM_PRIORITY, -1L)),
            Set.of()
        );
        final List<ThreadSnapshot> unregistered = List.of(
            new ThreadSnapshot(7L, "Folia Region Scheduler Thread #1", PoolId.of("unregistered"),
                Thread.State.RUNNABLE, false, Thread.NORM_PRIORITY, -1L),
            new ThreadSnapshot(9L, "Netty Epoll Server IO #0", PoolId.of("unregistered"),
                Thread.State.RUNNABLE, false, Thread.NORM_PRIORITY, -1L)
        );

        assertEquals(1, ThreadsSampler.countUnknown(unregistered, snapshot));
    }

    @Test
    void everyObservedPoolIsRegisteredWithItsOwnCoverage() throws IOException {
        final ThreadsBootstrap bootstrap = new ThreadsBootstrap();
        bootstrap.startWith(new ThreadsConfig(this.write("""
            thread-management:
              enabled: true
            """)));
        try {
            final ResourceSnapshot snapshot = bootstrap.currentStatus().snapshot();
            assertNotNull(snapshot, "a running layer must publish the canonical pool set");
            final Set<PoolId> ids = new HashSet<>();
            for (final PoolSnapshot pool : snapshot.pools()) {
                ids.add(pool.id());
            }
            assertEquals(Set.of(
                PoolId.REGION_EXECUTION,
                PoolId.COMPUTE,
                PoolId.COMPUTE_VIRTUAL,
                PoolId.CHUNK_WORKER,
                PoolId.CHUNK_IO,
                PoolId.NETWORK,
                PoolId.CHAT,
                PoolId.BACKGROUND,
                PoolId.SERVICE
            ), ids, "every observed pool has a spec, so the command can print it");
            for (final PoolId id : Set.of(PoolId.CHUNK_WORKER, PoolId.CHUNK_IO, PoolId.NETWORK)) {
                final PoolSnapshot pool = snapshot.pool(id).orElseThrow();
                assertEquals(CoverageLevel.L2, pool.coverage(), id + " is registered for accounting, not observed");
                assertEquals(1, pool.spec().minThreads(), id + " declares a managed floor");
            }
            for (final PoolId id : Set.of(PoolId.CHAT, PoolId.BACKGROUND)) {
                final PoolSnapshot pool = snapshot.pool(id).orElseThrow();
                assertEquals(CoverageLevel.L1, pool.coverage(), id + " is owned by Paper and only observed");
                assertEquals(0, pool.spec().minThreads(), id + " claims no managed floor");
            }
        } finally {
            bootstrap.shutdown();
        }
    }

    @Test
    void everyObservedPoolAccountsForItsOwnThreadsInTheUnknownCount() {
        final List<ThreadSnapshot> observed = List.of(
            new ThreadSnapshot(11L, "Netty NIO IO #0", PoolId.NETWORK,
                Thread.State.RUNNABLE, false, Thread.NORM_PRIORITY, -1L),
            new ThreadSnapshot(12L, "Tuff Common Worker #0", PoolId.CHUNK_WORKER,
                Thread.State.RUNNABLE, true, Thread.NORM_PRIORITY, -1L),
            new ThreadSnapshot(13L, "Tuff I/O Worker #0", PoolId.CHUNK_IO,
                Thread.State.WAITING, true, Thread.NORM_PRIORITY, -1L),
            new ThreadSnapshot(14L, "Async Chat Thread - #0", PoolId.CHAT,
                Thread.State.RUNNABLE, true, Thread.NORM_PRIORITY, -1L),
            new ThreadSnapshot(15L, "Worker-Main-1", PoolId.BACKGROUND,
                Thread.State.TIMED_WAITING, true, Thread.NORM_PRIORITY, -1L)
        );
        final ResourceSnapshot snapshot = new ResourceSnapshot(
            Instant.EPOCH, 1, 0, 1, 1, 0, 1, 0.0d, 0.0d, -1.0d,
            List.of(),
            observed,
            Set.of()
        );
        final List<ThreadSnapshot> unregistered = List.of(
            new ThreadSnapshot(11L, "Netty NIO IO #0", PoolId.of("unregistered"),
                Thread.State.RUNNABLE, false, Thread.NORM_PRIORITY, -1L),
            new ThreadSnapshot(12L, "Tuff Common Worker #0", PoolId.of("unregistered"),
                Thread.State.RUNNABLE, true, Thread.NORM_PRIORITY, -1L),
            new ThreadSnapshot(13L, "Tuff I/O Worker #0", PoolId.of("unregistered"),
                Thread.State.WAITING, true, Thread.NORM_PRIORITY, -1L),
            new ThreadSnapshot(14L, "Async Chat Thread - #0", PoolId.of("unregistered"),
                Thread.State.RUNNABLE, true, Thread.NORM_PRIORITY, -1L),
            new ThreadSnapshot(15L, "Worker-Main-1", PoolId.of("unregistered"),
                Thread.State.TIMED_WAITING, true, Thread.NORM_PRIORITY, -1L)
        );

        assertEquals(0, ThreadsSampler.countUnknown(unregistered, snapshot),
            "a thread listed by any probe is accounted, not unknown");
    }

    @Test
    void theKairosSeamsComeFromTheControllerAndTheServicePool() throws IOException, InterruptedException {
        final Path file = this.write("""
            thread-management:
              enabled: true
              region-execution:
                threads: 2
            """);
        final ThreadsBootstrap bootstrap = new ThreadsBootstrap();
        bootstrap.startWith(new ThreadsConfig(file));

        final KairosServices services = bootstrap.kairosServices();
        assertNotNull(services.budget(), "a running layer gives Kairos a budget port");
        final int usable = bootstrap.currentStatus().snapshot().usableCores();
        assertEquals(
            Math.max(2, usable + 2),
            services.budget().ceiling(2),
            "the ceiling is the controller's usable cores plus the region threads it already deducted"
        );

        final Thread supervisor = services.supervisors().create(
            "Tuff Kairos Supervisor", () -> { }, (thread, failure) -> { }
        );
        assertNotNull(supervisor, "the service pool is L2, so the provider must accept the thread");
        assertTrue(supervisor.getName().startsWith("Tuff Kairos Supervisor"), supervisor.getName());
        supervisor.start();
        supervisor.join(TimeUnit.SECONDS.toMillis(5L));
        assertFalse(supervisor.isAlive());

        bootstrap.shutdown();
    }

    @Test
    void aStoppedLayerHandsNoKairosSeamsOut() throws IOException {
        final Path file = this.write("""
            thread-management:
              enabled: false
            """);
        final ThreadsBootstrap bootstrap = new ThreadsBootstrap();
        bootstrap.startWith(new ThreadsConfig(file));
        bootstrap.shutdown();

        final KairosServices services = bootstrap.kairosServices();
        assertNull(services.budget(), "a stopped layer has no budget port to give");
        assertNull(
            services.supervisors().create("Tuff Kairos Supervisor", () -> { }, (thread, failure) -> { }),
            "without a runtime the scheduler builds its own daemon"
        );
    }

    private Path write(final String contents) throws IOException {
        final Path file = this.directory.resolve("tuff.yml");
        Files.writeString(file, contents, StandardCharsets.UTF_8);
        return file;
    }
}
