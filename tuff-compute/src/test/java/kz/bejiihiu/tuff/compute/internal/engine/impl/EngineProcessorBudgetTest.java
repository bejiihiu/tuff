package kz.bejiihiu.tuff.compute.internal.engine.impl;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.assertEventually;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.engine;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.millis;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.millisNanos;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.settings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runtime processor budget: the third factory argument and {@code applyProcessorBudget} are budgets,
 * not raw core counts, and a budget change reshapes the ceiling and the applied limit of an
 * automatically sized pool without losing work. The adaptive controller is the only writer of the
 * short-term limit, so a budget raise lifts the ceiling and leaves the current throttle alone.
 */
@Timeout(90)
class EngineProcessorBudgetTest {

    /** Permits of the default lane the tests below configure; part of the quota capacity. */
    private static final int LANE_PERMITS = 64;

    @Test
    void budgetChangesTheAutomaticPoolAndItsLimits() throws Exception {
        final EngineTestSupport.SettingsBuilder builder = settings()
            .autoWorkers(1, -1, Duration.ofSeconds(30))
            .metrics(new ComputeSettings.Metrics(false, Duration.ofSeconds(10), millis(20L)))
            .defaultLane()
            .grace(Duration.ofSeconds(1));
        final ComputeEngineImpl engine = engine(builder.build(), new EngineTestSupport.FakeClock(), 8);
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine);
        final CountDownLatch release = new CountDownLatch(1);
        compute.start();
        try {
            final int initial = engine.desiredWorkers();
            assertTrue(initial > 2, "an eight processor budget must start more than two workers");

            final List<CompletableFuture<Integer>> futures = new ArrayList<>();
            for (int index = 0; index < 6; index++) {
                futures.add(compute.submit(() -> {
                    release.await();
                    return 1;
                }));
            }
            assertEventually("the pool is at its starting size", Duration.ofSeconds(5), () ->
                engine.desiredWorkers() == initial);

            engine.applyProcessorBudget(3);
            assertEventually("a smaller budget caps the applied limit", Duration.ofSeconds(5), () ->
                engine.desiredWorkers() == 2
                    && engine.totalLimit() == engine.desiredWorkers() + LANE_PERMITS);

            // the ceiling moved, the controller keeps its short-term throttle: raising the budget does
            // not jump the limit back up on its own
            engine.applyProcessorBudget(8);
            assertEventually("a bigger budget lifts the ceiling only", Duration.ofSeconds(5), () ->
                engine.adaptiveController().maxLimit() == 7 && engine.desiredWorkers() == 2);

            release.countDown();
            for (final CompletableFuture<Integer> future : futures) {
                assertEquals(1, future.get(10L, TimeUnit.SECONDS));
            }
            assertEventually("no queued work was lost", Duration.ofSeconds(5), () -> compute.metrics().queuedTasks() == 0);
        } finally {
            release.countDown();
            compute.shutdown();
            assertTrue(compute.awaitTermination(Duration.ofSeconds(10)));
        }
    }

    @Test
    void budgetRaisesTheCeilingAndATinyBudgetShrinksTheLimit() {
        final EngineTestSupport.FakeClock clock = new EngineTestSupport.FakeClock();
        final ComputeEngineImpl engine = engine(
            settings()
                .autoWorkers(1, -1, Duration.ofSeconds(30))
                .defaultLane()
                .build(),
            clock,
            4
        );
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine);
        compute.start();
        try {
            final int initial = engine.desiredWorkers();
            assertEquals(3, initial, "an automatic pool keeps one processor as headroom");
            assertEquals(3, engine.adaptiveController().maxLimit(),
                "the ceiling is the budget minus that same headroom unit, so a grow cannot spend it");

            engine.applyProcessorBudget(7);
            assertEquals(6, engine.adaptiveController().maxLimit(), "the ceiling follows the budget minus one");
            assertEquals(initial, engine.desiredWorkers(), "the controller keeps its short-term throttle");

            engine.applyProcessorBudget(1);
            assertEventually("a tiny budget shrinks to the contract floor", Duration.ofSeconds(5), () ->
                engine.desiredWorkers() == 1 && engine.totalLimit() == 1 + LANE_PERMITS);
            assertEquals(1, engine.adaptiveController().maxLimit(), "the ceiling follows the budget down");
        } finally {
            compute.shutdown();
        }
    }

    @Test
    void aGrowNeverTakesTheHeadroomTheReliefFloorReserves() {
        // the contract: floor + headroom is a budget, the pool may run `floor` workers from it and no
        // more. min-threads 2, one reserved relief worker and the headroom unit make a budget of 4.
        final int reserved = 1;
        final int minThreads = 2;
        final int budget = minThreads + reserved + 1;
        final EngineTestSupport.FakeClock clock = new EngineTestSupport.FakeClock();
        final ComputeEngineImpl engine = engine(
            settings()
                .autoWorkers(minThreads, -1, Duration.ofSeconds(30))
                .adaptive(new ComputeSettings.Adaptive(1, -1, millis(100L), 5, 0.5d, 0.5d, 0.9d))
                .defaultLane()
                .build(),
            clock,
            budget,
            reserved
        );
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine);
        compute.start();
        try {
            assertEquals(minThreads + reserved, engine.adaptiveController().maxLimit(),
                "the ceiling is the protected floor: min-threads plus the reserved relief worker");

            // the controller asks for the whole machine: every sample says the pool is starved
            for (int sample = 0; sample < 1024; sample++) {
                engine.adaptiveController().recordSample(0L, millisNanos(1L), false);
            }
            clock.advance(Duration.ofSeconds(2));
            engine.evaluateAdaptiveNow();
            engine.evaluateAdaptiveNow();

            assertEquals(minThreads + reserved, engine.desiredWorkers(),
                "the pool sits on the ceiling and does not grow into the headroom unit");
            assertTrue(engine.desiredWorkers() < budget, "the budget unit is headroom, not a worker");
            assertEquals(minThreads + reserved, engine.metrics().concurrencyLimit());
        } finally {
            compute.shutdown();
        }
    }

    @Test
    void explicitMaximumCapsThePoolAndSurvivesABudgetRaise() {
        final ComputeEngineImpl engine = engine(
            settings()
                .autoWorkers(1, 5, Duration.ofSeconds(30))
                .metrics(new ComputeSettings.Metrics(false, Duration.ofSeconds(10), millis(20L)))
                .defaultLane()
                .build(),
            new EngineTestSupport.FakeClock(),
            8
        );
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine);
        compute.start();
        try {
            assertEquals(5, engine.desiredWorkers(), "the explicit maximum is the starting size");
            engine.applyProcessorBudget(100);
            assertEquals(5, engine.desiredWorkers(), "explicit maxThreads is the ceiling");
            assertEquals(5, engine.adaptiveController().maxLimit(), "the controller cannot exceed it either");
            assertEquals(5 + LANE_PERMITS, engine.totalLimit());
        } finally {
            compute.shutdown();
        }
    }

    @Test
    void minimumWinsOverASmallBudget() {
        final ComputeEngineImpl engine = engine(
            settings().autoWorkers(4, -1, Duration.ofSeconds(30)).defaultLane().build(),
            new EngineTestSupport.FakeClock(),
            8
        );
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine);
        compute.start();
        try {
            engine.applyProcessorBudget(2);
            assertTrue(engine.desiredWorkers() >= 4, "configured minimum must be kept");
            assertTrue(engine.totalLimit() >= 4);
        } finally {
            compute.shutdown();
        }
    }

    @Test
    void fixedPoolIgnoresTheBudget() {
        final ComputeEngineImpl engine = engine(
            settings().fixedWorkers(3).defaultLane().build(),
            new EngineTestSupport.FakeClock(),
            8
        );
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine);
        compute.start();
        try {
            engine.applyProcessorBudget(1);
            engine.applyProcessorBudget(100);
            assertEquals(3, engine.desiredWorkers());
            assertEquals(3 + LANE_PERMITS, engine.totalLimit());
        } finally {
            compute.shutdown();
        }
    }

    @Test
    void budgetOutsideRunningStateIsANoOp() {
        final ComputeEngineImpl engine = engine(
            settings().autoWorkers(1, -1, Duration.ofSeconds(30)).build(),
            new EngineTestSupport.FakeClock(),
            8
        );
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine);
        engine.applyProcessorBudget(2);
        assertEquals(0, engine.desiredWorkers(), "before start there is no pool to resize");
        compute.start();
        assertTrue(engine.desiredWorkers() >= 1);
        compute.shutdown();
        try {
            assertTrue(compute.awaitTermination(Duration.ofSeconds(10)));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        engine.applyProcessorBudget(1);
        assertEquals(AsyncComputeScheduler.SchedulerState.TERMINATED, compute.state());
    }

    @Test
    void adaptiveDecisionsNeverExceedTheBudget() {
        final EngineTestSupport.FakeClock clock = new EngineTestSupport.FakeClock();
        final ComputeEngineImpl engine = engine(
            settings()
                .autoWorkers(1, 8, Duration.ofSeconds(30))
                .adaptive(new ComputeSettings.Adaptive(1, 8, millis(100L), 5, 0.5d, 0.5d, 0.9d))
                .defaultLane()
                .build(),
            clock,
            8
        );
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine);
        compute.start();
        try {
            engine.applyProcessorBudget(3);
            assertEquals(2, engine.desiredWorkers(), "the budget target caps the applied limit");
            assertEquals(2 + LANE_PERMITS, engine.totalLimit());

            for (int sample = 0; sample < 1024; sample++) {
                engine.adaptiveController().recordSample(0L, millisNanos(1L), false);
            }
            clock.advance(Duration.ofSeconds(2));
            engine.evaluateAdaptiveNow();
            engine.evaluateAdaptiveNow();
            assertTrue(engine.desiredWorkers() <= 2, "the controller must not fight the budget ceiling");
            assertEquals(engine.desiredWorkers() + LANE_PERMITS, engine.totalLimit());
        } finally {
            compute.shutdown();
        }
    }

    @Test
    void nonPositiveBudgetIsRejected() {
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine(
            settings().autoWorkers(1, -1, Duration.ofSeconds(30)).build(),
            new EngineTestSupport.FakeClock(),
            8
        ));
        assertThrows(IllegalArgumentException.class, () -> compute.applyProcessorBudget(0));
        assertThrows(IllegalArgumentException.class, () -> compute.applyProcessorBudget(-3));
    }
}
