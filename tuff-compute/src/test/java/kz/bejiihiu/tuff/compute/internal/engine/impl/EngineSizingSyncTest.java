package kz.bejiihiu.tuff.compute.internal.engine.impl;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeCancelledException;
import kz.bejiihiu.tuff.compute.ComputeRequest;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ComputeTaskHandle;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.OverflowPolicy;
import kz.bejiihiu.tuff.compute.SchedulerMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.assertEventually;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.cancellationOf;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.engine;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.millis;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.millisNanos;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.settings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pool size, its concurrency gate and the quota total limit are one number in three places.
 *
 * <p>The adaptive controller owns that number: one decision has to move all three together, or a
 * pool of four workers would admit three bodies and a shrink would leave a stale limit behind. These
 * tests pin it down through the public scheduler: they count bodies that are actually executing at the
 * same time, they do not look at internals that could agree with each other while the work still does
 * not run.
 */
@Timeout(120)
class EngineSizingSyncTest {

    /** Permits of the default lane the capacity arithmetic below has to account for. */
    private static final int LANE_PERMITS = 64;

    @Test
    void aControllerDecisionMovesThePoolGateAndQuotaTogether() throws Exception {
        final ComputeSettings built = settings()
            .autoWorkers(1, -1, Duration.ofSeconds(30))
            .metrics(new ComputeSettings.Metrics(true, false, Duration.ofSeconds(10), false, millis(20L)))
            .adaptive(new ComputeSettings.Adaptive(true, 1, -1, millis(100L), 5, 0.5d, 0.5d, 0.9d))
            .laneWithoutNormalSpill(LANE_PERMITS)
            .grace(Duration.ofSeconds(1))
            .build();
        final EngineTestSupport.FakeClock clock = new EngineTestSupport.FakeClock();
        final ComputeEngineImpl engine = engine(built, clock, 4);
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch threeRunning = new CountDownLatch(3);
        final AtomicInteger running = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        final List<CompletableFuture<Integer>> futures = new ArrayList<>();
        compute.start();
        try {
            for (int index = 0; index < 8; index++) {
                futures.add(compute.submit(() -> {
                    peak.accumulateAndGet(running.incrementAndGet(), Math::max);
                    threeRunning.countDown();
                    try {
                        release.await();
                    } finally {
                        running.decrementAndGet();
                    }
                    return 1;
                }));
            }
            assertTrue(threeRunning.await(10L, TimeUnit.SECONDS),
                "the pool started three workers but only " + peak.get() + " bodies could run");
            assertTrue(peak.get() <= 3, "the quota admitted more bodies than the pool has workers");
            assertEquals(3, engine.desiredWorkers(), "the pool must be at its starting limit");
            assertEquals(3 + LANE_PERMITS, engine.totalLimit(), "the quota limit must follow the pool");
            assertTrue(compute.metrics().concurrencyLimit() == 3);

            // a shrink is one decision, and it moves the pool, the gate and the quota in one step
            for (int sample = 0; sample < 10; sample++) {
                engine.adaptiveController().recordSample(millisNanos(100L), millisNanos(1L), false);
            }
            clock.advance(Duration.ofSeconds(2));
            engine.evaluateAdaptiveNow();
            assertEventually("an idle pool shrinks and the limit shrinks with it", Duration.ofSeconds(10), () ->
                engine.desiredWorkers() == 1
                    && engine.totalLimit() == 1 + LANE_PERMITS
                    && compute.metrics().concurrencyLimit() == 1);

            release.countDown();
            for (final CompletableFuture<Integer> future : futures) {
                assertEquals(1, future.get(10L, TimeUnit.SECONDS));
            }
            assertTrue(peak.get() <= 3, "the pool never ran more bodies than its ceiling");
        } finally {
            release.countDown();
            compute.shutdown();
            assertTrue(compute.awaitTermination(Duration.ofSeconds(10)));
        }
    }

    @Test
    void aBudgetRaiseLiftsTheCeilingAndAShrinkKeepsEveryTask() throws Exception {
        final ComputeSettings built = settings()
            .autoWorkers(1, -1, Duration.ofSeconds(30))
            .metrics(new ComputeSettings.Metrics(true, false, Duration.ofSeconds(10), false, millis(20L)))
            .laneWithoutNormalSpill(LANE_PERMITS)
            .grace(Duration.ofSeconds(1))
            .build();
        final ComputeEngineImpl engine = engine(built, new EngineTestSupport.FakeClock(), 2);
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch oneRunning = new CountDownLatch(1);
        final AtomicInteger running = new AtomicInteger();
        final List<CompletableFuture<Integer>> futures = new ArrayList<>();
        compute.start();
        try {
            for (int index = 0; index < 10; index++) {
                futures.add(compute.submit(() -> {
                    running.incrementAndGet();
                    oneRunning.countDown();
                    try {
                        release.await();
                    } finally {
                        running.decrementAndGet();
                    }
                    return 1;
                }));
            }
            assertTrue(oneRunning.await(10L, TimeUnit.SECONDS), "one worker was expected to start");
            assertEquals(1, engine.desiredWorkers(), "a two processor budget leaves one worker");

            engine.applyProcessorBudget(6);
            assertEquals(6, engine.adaptiveController().maxLimit(),
                "a raised budget lifts the ceiling of the controller");
            assertEquals(1, engine.desiredWorkers(),
                "the controller keeps its short-term throttle, so the pool does not jump");

            engine.applyProcessorBudget(1);
            assertEventually("a smaller budget keeps pool and limit together", Duration.ofSeconds(10), () ->
                engine.desiredWorkers() == 1 && engine.totalLimit() == 1 + LANE_PERMITS);
            assertEquals(1, running.get(), "a shrink must not interrupt the running body");

            release.countDown();
            for (final CompletableFuture<Integer> future : futures) {
                assertEquals(1, future.get(10L, TimeUnit.SECONDS));
            }
            assertEventually("no queued work was lost by the shrinks", Duration.ofSeconds(10), () ->
                compute.metrics().queuedTasks() == 0);
        } finally {
            release.countDown();
            compute.shutdown();
            assertTrue(compute.awaitTermination(Duration.ofSeconds(10)));
        }
    }

    @Test
    void snapshotsExposeEvictionsAndCancellationReasons() throws Exception {
        final ConsumerPolicy dropOldest = new ConsumerPolicy(
            true,
            ConsumerPolicy.defaults().concurrencyLimit(),
            1,
            1.0d,
            OverflowPolicy.DROP_OLDEST,
            Duration.ZERO
        );
        final ComputeSettings built = settings()
            .fixedWorkers(1)
            .overflow(OverflowPolicy.DROP_OLDEST)
            .defaultPolicy(dropOldest)
            .grace(Duration.ofSeconds(1))
            .build();
        final ComputeEngineImpl engine = engine(built, new EngineTestSupport.FakeClock());
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine);
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        compute.start();
        try {
            final ComputeTaskHandle<Integer> blocking = compute.enqueue(ComputeRequest.of(() -> {
                started.countDown();
                release.await();
                return 1;
            }));
            assertTrue(started.await(10L, TimeUnit.SECONDS));

            final ComputeTaskHandle<Integer> evicted = compute.enqueue(ComputeRequest.of(() -> 2));
            final ComputeTaskHandle<Integer> survivor = compute.enqueue(ComputeRequest.of(() -> 3));
            assertEquals(ComputeCancelledException.Reason.EVICTED, cancellationOf(evicted.future()).reason());

            assertEventually("the eviction reaches the public snapshot", Duration.ofSeconds(5), () -> {
                final SchedulerMetrics metrics = compute.metrics();
                return metrics.evictedTasks() == 1L
                    && metrics.cancelledByReason().get(ComputeCancelledException.Reason.EVICTED) == 1L
                    && metrics.cancelledTasks() == 1L;
            });

            assertTrue(blocking.cancel(), "a running task must accept a cancellation request");
            release.countDown();
            assertEquals(ComputeCancelledException.Reason.CALLER, cancellationOf(blocking.future()).reason());
            assertEquals(3, survivor.future().get(10L, TimeUnit.SECONDS));

            assertEventually("the reason map covers every cancellation", Duration.ofSeconds(5), () -> {
                final SchedulerMetrics metrics = compute.metrics();
                final long byReason = metrics.cancelledByReason().values().stream()
                    .mapToLong(Long::longValue)
                    .sum();
                return metrics.evictedTasks() == 1L
                    && metrics.cancelledByReason().get(ComputeCancelledException.Reason.CALLER) == 1L
                    && metrics.cancelledByReason().get(ComputeCancelledException.Reason.EVICTED) == 1L
                    && metrics.cancelledTasks() == 2L
                    && byReason == metrics.cancelledTasks();
            });
        } finally {
            release.countDown();
            compute.shutdown();
            assertTrue(compute.awaitTermination(Duration.ofSeconds(10)));
        }
    }
}
