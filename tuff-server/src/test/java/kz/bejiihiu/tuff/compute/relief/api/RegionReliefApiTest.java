package kz.bejiihiu.tuff.compute.relief.api;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import kz.bejiihiu.tuff.api.compute.ReliefExecution;
import kz.bejiihiu.tuff.api.compute.ReliefHandle;
import kz.bejiihiu.tuff.api.compute.ReliefOutcome;
import kz.bejiihiu.tuff.api.compute.ReliefRequest;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.OverflowPolicy;
import kz.bejiihiu.tuff.compute.RegionRelief;
import kz.bejiihiu.tuff.compute.RegionReliefOwner;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.compute.internal.engine.impl.ComputeSchedulers;
import kz.bejiihiu.tuff.compute.internal.spi.ComputeBudgetPort;
import kz.bejiihiu.tuff.compute.internal.spi.ComputeThreadFactoryPort;
import kz.bejiihiu.tuff.compute.internal.util.ComputeClock;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The plugin relief API against the real engine: real queue, real workers, real consumer.
 *
 * <p>Only the region is a stand-in - a single threaded executor whose thread plays the region thread,
 * because a unit test cannot tick a region. Everything below it is the production relief path: the
 * request goes through {@code RegionReliefImpl} and the {@code region-relief} consumer, so these
 * tests prove the API is wired to the engine and not to a second queue of its own.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class RegionReliefApiTest {

    private final AtomicBoolean pluginEnabled = new AtomicBoolean(true);
    private final Plugin plugin = plugin(this.pluginEnabled);
    private final World world = world();
    private final List<ReliefOutcome<String>> outcomes = new CopyOnWriteArrayList<>();
    private final AtomicInteger snapshots = new AtomicInteger();
    private final AtomicInteger computes = new AtomicInteger();
    private final AtomicReference<Thread> computeThread = new AtomicReference<>();
    private final AtomicReference<Thread> callbackThread = new AtomicReference<>();
    private final List<TestRegion> regions = new CopyOnWriteArrayList<>();

    private AsyncComputeScheduler scheduler;
    private RegionRelief relief;
    private ExecutorService region;
    private Thread regionThread;
    private RegionReliefApi api;

    @BeforeEach
    void startEngine() throws Exception {
        this.start(2, 8);
    }

    @AfterEach
    void stopEverything() throws InterruptedException {
        this.stopEngine();
    }

    @Test
    void anAcceptedRequestRunsOnAWorkerAndAppliesOnTheRegionThread() throws Exception {
        final ReliefHandle handle = this.submit(this.request(null, this.upperCase()));

        assertEquals(ReliefExecution.ASYNC, handle.execution());
        this.awaitConvergence("the engine applied the result", Duration.ofSeconds(10L),
            () -> this.relief.metrics().completed() == 1L);
        final ReliefOutcome.Applied<String> applied = asApplied(this.outcomes.get(0));
        assertEquals("SNAPSHOT", applied.value());
        assertEquals(ReliefExecution.ASYNC, applied.execution());
        assertEquals(1, this.computes.get(), "the body ran once");
        assertSame(this.regionThread, this.callbackThread.get(), "the callback must run on the region thread");
        assertFalse(this.regionThread == this.computeThread.get(), "the body must run off the region thread");
        assertTrue(handle.isDone());
    }

    @Test
    void theRequestIsCountedByTheEngineAndNotByASecondQueue() throws Exception {
        this.submit(this.request(null, this.upperCase()));

        this.awaitConvergence("the engine counted the submission", Duration.ofSeconds(10L),
            () -> this.relief.metrics().accepted() == 1L);
        assertEquals(1L, this.relief.metrics().requests(), "one submission, one relief request");
        assertTrue(this.relief.metrics().consumerRegistered(), "relief work goes to region-relief");
    }

    @Test
    void aRefusedSubmissionFallsBackToInlineAndStillDelivers() throws Exception {
        // one request in flight is the whole cap: the next one cannot wait for a worker
        this.restart(1, 1);
        final CountDownLatch release = new CountDownLatch(1);
        final ReliefHandle first = this.submit(this.request(null, value -> {
            if (!release.await(10L, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the gate was never released");
            }
            return value.toUpperCase(Locale.ROOT);
        }));
        assertEquals(ReliefExecution.ASYNC, first.execution());

        final ReliefHandle second = this.submit(this.request(null, this.upperCase()));
        assertEquals(ReliefExecution.INLINE, second.execution(), "the cap sends the next request inline");
        release.countDown();

        this.awaitConvergence("both requests report an outcome", Duration.ofSeconds(10L),
            () -> this.outcomes.size() == 2);
        assertTrue(this.outcomes.stream().anyMatch(outcome -> outcome.execution() == ReliefExecution.INLINE),
            "the second request reports that it ran inline");
        assertTrue(this.relief.metrics().inlineFallbacks() >= 1L);
    }

    @Test
    void aZeroBudgetIsRefusedWithoutReachingTheEngine() throws Exception {
        final ReliefHandle handle = this.submit(this.request(Duration.ZERO, this.upperCase()));

        assertEquals(ReliefExecution.REFUSED, handle.execution());
        assertEquals(0L, this.relief.metrics().requests(), "a refusal never reaches the relief service");
        assertEquals(0, this.outcomes.size(), "and has no callback");
        assertEquals(0, this.snapshots.get(), "and takes no snapshot");
    }

    @Test
    void aResultThatMissesTheBudgetIsDiscardedAsExpired() throws Exception {
        final long startedBefore = System.nanoTime();
        final CountDownLatch release = new CountDownLatch(1);
        final ReliefHandle handle = this.submit(this.request(Duration.ofMillis(2L), value -> {
            if (!release.await(10L, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the gate was never released");
            }
            return value.toUpperCase(Locale.ROOT);
        }));

        this.awaitConvergence("the budget is spent", Duration.ofSeconds(10L),
            () -> System.nanoTime() - startedBefore > TimeUnit.MILLISECONDS.toNanos(50L));
        release.countDown();

        this.awaitConvergence("the late result was handled", Duration.ofSeconds(10L),
            () -> this.outcomes.size() == 1);
        final ReliefOutcome.Rejected<String> rejected = asRejected(this.outcomes.get(0));
        assertEquals(ReliefOutcome.Reason.EXPIRED, rejected.reason());
        assertTrue(handle.isDone());
    }

    @Test
    void cancellingOnTheRegionThreadReportsOneCancellation() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final ReliefHandle handle = this.submit(this.request(null, value -> {
            if (!release.await(10L, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the gate was never released");
            }
            return value.toUpperCase(Locale.ROOT);
        }));

        assertTrue(this.onRegion(handle::cancel));
        release.countDown();

        final ReliefOutcome.Rejected<String> rejected = asRejected(this.outcomes.get(0));
        assertEquals(ReliefOutcome.Reason.CANCELLED, rejected.reason());
        this.awaitConvergence("the engine released the request", Duration.ofSeconds(10L),
            () -> this.relief.metrics().inFlight() == 0);
        assertEquals(1, this.outcomes.size(), "a cancelled request reports one outcome");
        assertFalse(this.onRegion(handle::cancel), "cancellation is idempotent");
    }

    @Test
    void shutdownRefusesNewSubmissionsAndLetsRunningOnesFinish() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final ReliefHandle running = this.submit(this.request(null, value -> {
            if (!release.await(10L, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the gate was never released");
            }
            return value.toUpperCase(Locale.ROOT);
        }));

        this.api.shutdown();
        assertTrue(this.api.isShutdown());
        final ReliefRequest<String, String> late = this.request(null, this.upperCase());
        this.pluginEnabled.set(false);
        final IllegalStateException refused = assertThrows(IllegalStateException.class, () -> this.api.submit(late));
        assertTrue(refused.getMessage().contains("shut down"), refused.getMessage());
        this.pluginEnabled.set(true);

        release.countDown();
        this.awaitConvergence("the in-flight request survived the shutdown", Duration.ofSeconds(10L),
            () -> this.outcomes.size() == 1);
        assertInstanceOf(ReliefOutcome.Applied.class, this.outcomes.get(0));
        assertTrue(running.isDone());
    }

    @Test
    void submittingFromAThreadThatDoesNotOwnTheRegionIsRejected() {
        final ReliefRequest<String, String> request = this.request(null, this.upperCase());

        final IllegalStateException refused =
            assertThrows(IllegalStateException.class, () -> this.api.submit(request));
        assertTrue(refused.getMessage().contains(this.regionThread.getName()), refused.getMessage());
        assertEquals(0L, this.relief.metrics().requests());
    }

    @Test
    void aDisabledPluginIsRejectedAtSubmit() throws Exception {
        final ReliefRequest<String, String> request = this.request(null, this.upperCase());
        this.pluginEnabled.set(false);

        final IllegalStateException refused = this.onRegion(() -> {
            try {
                this.api.submit(request);
            } catch (final IllegalStateException expected) {
                return expected;
            }
            throw new AssertionError("a disabled plugin must not get a relief request");
        });
        assertTrue(refused.getMessage().contains("not enabled"), refused.getMessage());
        assertEquals(0L, this.relief.metrics().requests());
    }

    private void restart(final int workers, final int inFlightCap) throws Exception {
        this.stopEngine();
        this.outcomes.clear();
        this.snapshots.set(0);
        this.computes.set(0);
        this.computeThread.set(null);
        this.callbackThread.set(null);
        this.start(workers, inFlightCap);
    }

    private void start(final int workers, final int inFlightCap) throws Exception {
        this.scheduler = ComputeSchedulers.create(
            compute(workers),
            ComputeClock.system(),
            ComputeBudgetPort.fixed(8, "relief-api-test"),
            ComputeThreadFactoryPort.legacy(),
            new RegionReliefSettings(inFlightCap, 0, RegionReliefSettings.defaultConsumerPolicy())
        );
        this.scheduler.start();
        this.relief = this.scheduler.regionRelief().orElseThrow();
        this.region = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "relief-api-test-region"));
        this.regionThread = this.region.submit(Thread::currentThread).get(10L, TimeUnit.SECONDS);
        this.api = new RegionReliefApi(this.relief, this::resolveOwner);
    }

    private void stopEngine() throws InterruptedException {
        if (this.api != null) {
            this.api.shutdown();
            this.api = null;
        }
        if (this.scheduler != null) {
            this.scheduler.shutdown(Duration.ZERO);
            this.scheduler.awaitTermination(Duration.ofSeconds(10L));
            this.scheduler = null;
        }
        if (this.region != null) {
            this.region.shutdownNow();
            this.region.awaitTermination(5L, TimeUnit.SECONDS);
            this.region = null;
        }
        this.regionThread = null;
        this.relief = null;
        this.regions.forEach(region -> assertTrue(region.escaped.isEmpty(),
            "a region task must never throw into the region executor: " + region.escaped));
        this.regions.clear();
    }

    private RegionReliefOwner resolveOwner(final ReliefRequest<?, ?> request) {
        if (Thread.currentThread() != this.regionThread) {
            throw new IllegalStateException(
                "relief requests must be submitted from the region thread " + this.regionThread.getName()
                    + ", not from " + Thread.currentThread().getName()
            );
        }
        // a fresh owner per call on purpose: the engine keys its per-region state by owner equality, so
        // this also proves that the identity of the owner is what carries the per-region in-flight cap
        final TestRegion owner = new TestRegion(this.region, this.regionThread);
        this.regions.add(owner);
        return owner;
    }

    private ReliefHandle submit(final ReliefRequest<String, String> request) throws Exception {
        return this.onRegion(() -> this.api.submit(request));
    }

    private ReliefRequest<String, String> request(
        final @Nullable Duration budget,
        final ReliefRequest.Computation<String, String> compute
    ) {
        final ReliefRequest.Builder<String, String> builder =
            ReliefRequest.<String, String>builder(this.plugin, this.world, 0, 0)
                .label("server-test")
                .snapshot(this::snapshot)
                .compute(compute)
                .complete(outcome -> {
                    this.callbackThread.set(Thread.currentThread());
                    this.outcomes.add(outcome);
                });
        if (budget != null) {
            builder.waitBudget(budget);
        }
        return builder.build();
    }

    private ReliefRequest.Computation<String, String> upperCase() {
        return value -> {
            this.computes.incrementAndGet();
            this.computeThread.set(Thread.currentThread());
            return value.toUpperCase(Locale.ROOT);
        };
    }

    private String snapshot() {
        this.snapshots.incrementAndGet();
        assertSame(this.regionThread, Thread.currentThread(), "a snapshot is always taken on the region thread");
        return "snapshot";
    }

    private <T> T onRegion(final Callable<T> action) throws Exception {
        return this.region.submit(action).get(10L, TimeUnit.SECONDS);
    }

    private void awaitConvergence(final String what, final Duration timeout, final BooleanSupplier condition) {
        final long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    @SuppressWarnings("unchecked")
    private static ReliefOutcome.Applied<String> asApplied(final ReliefOutcome<String> outcome) {
        assertInstanceOf(ReliefOutcome.Applied.class, outcome);
        return (ReliefOutcome.Applied<String>) outcome;
    }

    @SuppressWarnings("unchecked")
    private static ReliefOutcome.Rejected<String> asRejected(final ReliefOutcome<String> outcome) {
        assertInstanceOf(ReliefOutcome.Rejected.class, outcome);
        return (ReliefOutcome.Rejected<String>) outcome;
    }

    private static ComputeSettings compute(final int workers) {
        return new ComputeSettings(
            new ComputeSettings.Workers(workers, 1, workers, Duration.ofSeconds(30), "relief-api-test-worker"),
            new ComputeSettings.QueueSettings(64, OverflowPolicy.REJECT),
            ComputeSettings.Scheduling.defaults(),
            new ComputeSettings.Consumers(ConsumerPolicy.defaults(), Map.of(), true),
            new ComputeSettings.Metrics(false, Duration.ofSeconds(10), Duration.ofMillis(20)),
            ComputeSettings.Adaptive.defaults(),
            new ComputeSettings.Lanes(new ComputeSettings.Lanes.Virtual(64, Duration.ofHours(1L), 0)),
            Duration.ofSeconds(3)
        );
    }

    private static Plugin plugin(final AtomicBoolean enabled) {
        final Logger logger = Logger.getLogger("relief-api-test");
        logger.setUseParentHandlers(false);
        return (Plugin) Proxy.newProxyInstance(
            Plugin.class.getClassLoader(),
            new Class<?>[] {Plugin.class},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "getName" -> "relief-api-test";
                case "getLogger" -> logger;
                case "isEnabled" -> enabled.get();
                case "toString" -> "ReliefApiTestPlugin";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == arguments[0];
                default -> throw new UnsupportedOperationException(method.getName());
            }
        );
    }

    private static World world() {
        return (World) Proxy.newProxyInstance(
            World.class.getClassLoader(),
            new Class<?>[] {World.class},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "getName" -> "relief-api-test-world";
                case "toString" -> "ReliefApiTestWorld";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == arguments[0];
                default -> throw new UnsupportedOperationException(method.getName());
            }
        );
    }

    /**
     * A region thread and the port back to it.
     *
     * <p>Equality is the region thread, which is what the real owner derives from the Folia region id:
     * one live region, one identity, whatever the number of request objects.
     */
    private static final class TestRegion implements RegionReliefOwner {

        private final ExecutorService region;
        private final Thread thread;
        private final List<Throwable> escaped = new CopyOnWriteArrayList<>();

        private TestRegion(final ExecutorService region, final Thread thread) {
            this.region = region;
            this.thread = thread;
        }

        @Override
        public Thread thread() {
            return this.thread;
        }

        @Override
        public boolean isCurrent(final long epoch) {
            return true;
        }

        @Override
        public boolean isStopped() {
            return false;
        }

        @Override
        public void runOnOwner(final Runnable task) {
            if (Thread.currentThread() == this.thread) {
                task.run();
                return;
            }
            this.region.execute(() -> {
                try {
                    task.run();
                } catch (final Throwable failure) {
                    this.escaped.add(failure);
                }
            });
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof TestRegion candidate && candidate.thread == this.thread;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this.thread);
        }
    }
}
