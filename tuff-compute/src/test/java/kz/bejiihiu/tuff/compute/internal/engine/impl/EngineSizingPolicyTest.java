package kz.bejiihiu.tuff.compute.internal.engine.impl;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ComputeTask;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.internal.util.ComputeClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.awaitUntil;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.engine;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.millis;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.settings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The one sizing policy of the engine, exercised end to end on the real pool.
 *
 * <p>Two signals share one decision: queue pressure grows a stalled pool (work that cannot start
 * because every worker is blocked behind something), and AIMD keeps its congestion role for a pool
 * that is finishing work. The tests below pin the three properties the policy must have - it reaches
 * the ceiling under pressure, it returns to the floor when idle, and it does not flap while doing
 * either.
 *
 * <p>Every test uses the frozen clock the engine already supports: a window is one
 * {@code clock.advance} plus one {@code sampleNow}/{@code evaluateAdaptiveNow} pair, never a sleep.
 */
@Timeout(60)
class EngineSizingPolicyTest {

    /** Lane permits of the lane these tests configure; part of the quota capacity arithmetic. */
    private static final int LANE_PERMITS = 8;

    /** Blocked submissions used to saturate the queue. Far more than the pool may ever run. */
    private static final int BLOCKED_TASKS = 32;

    /** Ceiling the pressure scenario is configured with. */
    private static final int CEILING = 8;

    /**
     * A queue that is full of work nobody can start must still grow the pool.
     *
     * <p>This is the case the adaptive signal cannot see: not a single task finishes, so Little's law
     * has nothing to measure. The queue depth is the only honest input, and it has to reach the
     * configured maximum rather than stopping at the size the budget resolved at construction.
     *
     * @throws Exception if a blocked task does not complete or the pool does not stop
     */
    @Test
    void aStalledBacklogGrowsThePoolToItsCeiling() throws Exception {
        final EngineTestSupport.FakeClock clock = new EngineTestSupport.FakeClock();
        final ComputeEngineImpl computeEngine = pressureEngine(clock);
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(computeEngine);
        final CountDownLatch release = new CountDownLatch(1);
        final List<CompletableFuture<Integer>> futures = new ArrayList<>();
        compute.start();
        try {
            assertEquals(7, compute.metrics().totalWorkers(), "an eight processor budget starts seven workers");
            driveToFloor(clock, computeEngine);

            for (int index = 0; index < BLOCKED_TASKS; index++) {
                futures.add(compute.submit(blocking(release)));
            }
            awaitUntil("the blocked backlog is queued", Duration.ofSeconds(10L),
                () -> compute.metrics().queuedTasks() >= BLOCKED_TASKS - 1);

            driveWindows(clock, computeEngine, 16);

            assertEquals(CEILING, computeEngine.desiredWorkers(),
                "a fully stalled backlog must grow the pool to its ceiling");
            awaitUntil("the grown workers are alive", Duration.ofSeconds(10L),
                () -> compute.metrics().totalWorkers() == CEILING);
            assertEquals(CEILING + LANE_PERMITS, computeEngine.totalLimit(),
                "the quota capacity follows the grown pool");

            release.countDown();
            for (final CompletableFuture<Integer> future : futures) {
                assertEquals(1, future.get(10L, TimeUnit.SECONDS));
            }
        } finally {
            release.countDown();
            compute.shutdown();
            assertTrue(compute.awaitTermination(Duration.ofSeconds(10L)));
        }
    }

    /**
     * An idle pool must give its workers back down to the configured floor.
     *
     * <p>The floor is {@code min-threads} plus the relief reserve, so a shrink can never take away
     * the worker the relief path is holding for itself.
     *
     * @throws Exception if the pool does not stop
     */
    @Test
    void anIdlePoolReturnsToTheFloor() throws Exception {
        final EngineTestSupport.FakeClock clock = new EngineTestSupport.FakeClock();
        final ComputeEngineImpl computeEngine = pressureEngine(clock);
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(computeEngine);
        compute.start();
        try {
            assertEquals(7, compute.metrics().totalWorkers(), "an eight processor budget starts seven workers");
            driveToFloor(clock, computeEngine);

            assertEquals(1, computeEngine.desiredWorkers(), "an idle pool returns to its floor");
            awaitUntil("the surplus workers retired", Duration.ofSeconds(10L),
                () -> compute.metrics().totalWorkers() == 1);

            // and it stays there: more idle windows must not take the last worker away
            for (int window = 0; window < 5; window++) {
                driveWindow(clock, computeEngine);
            }
            assertEquals(1, computeEngine.desiredWorkers(), "the floor is never undershot");
        } finally {
            compute.shutdown();
            assertTrue(compute.awaitTermination(Duration.ofSeconds(10L)));
        }
    }

    /**
     * Growth is bounded, monotone and stops at the ceiling.
     *
     * <p>The point of the test is the count: a pressure grower racing an AIMD shrinker would show up
     * as more size changes than the pool has steps between floor and ceiling. A blocked queue offers
     * no latency samples, so there is nothing for the congestion signal to push against and the
     * policy must settle after one climb.
     *
     * @throws Exception if a blocked task does not complete or the pool does not stop
     */
    @Test
    void growthIsBoundedAndDoesNotFightTheController() throws Exception {
        final EngineTestSupport.FakeClock clock = new EngineTestSupport.FakeClock();
        final ComputeEngineImpl computeEngine = pressureEngine(clock);
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(computeEngine);
        final CountDownLatch release = new CountDownLatch(1);
        final List<CompletableFuture<Integer>> futures = new ArrayList<>();
        compute.start();
        try {
            driveToFloor(clock, computeEngine);
            for (int index = 0; index < BLOCKED_TASKS; index++) {
                futures.add(compute.submit(blocking(release)));
            }
            awaitUntil("the blocked backlog is queued", Duration.ofSeconds(10L),
                () -> compute.metrics().queuedTasks() >= BLOCKED_TASKS - 1);

            final List<Integer> sizes = new ArrayList<>();
            sizes.add(computeEngine.desiredWorkers());
            for (int window = 0; window < 20; window++) {
                driveWindow(clock, computeEngine);
                sizes.add(computeEngine.desiredWorkers());
            }

            int changes = 0;
            int previous = sizes.getFirst();
            for (final int size : sizes) {
                assertTrue(size >= 1 && size <= CEILING, "the policy left its bounds with " + size);
                assertTrue(size >= previous, "growth must not be undone by a competing shrink: " + sizes);
                if (size != previous) {
                    changes++;
                }
                previous = size;
            }
            assertTrue(changes <= CEILING - 1, "a climb of " + changes + " steps is flapping: " + sizes);
            assertEquals(CEILING, sizes.getLast(), "the climb must end at the ceiling: " + sizes);
            assertEquals(CEILING, sizes.get(sizes.size() - 5),
                "the last windows must hold the ceiling instead of oscillating: " + sizes);

            release.countDown();
            for (final CompletableFuture<Integer> future : futures) {
                assertEquals(1, future.get(10L, TimeUnit.SECONDS));
            }
        } finally {
            release.countDown();
            compute.shutdown();
            assertTrue(compute.awaitTermination(Duration.ofSeconds(10L)));
        }
    }

    /**
     * A consumer that keeps its own queue full must not starve a consumer that submits once.
     *
     * <p>The dispatch scan visits every admitted consumer and picks the backlogged one with the least
     * virtual service, so a returning consumer is aligned to the stream that is being served and gets
     * its turn next. One worker is enough to prove it: with two workers the cold task could simply
     * find a free thread.
     *
     * @throws Exception if a task does not complete or the pool does not stop
     */
    @Test
    void aHotConsumerCannotStarveAColdOneOnASingleWorkerPool() throws Exception {
        final ComputeSettings configuration = settings()
            .fixedWorkers(1)
            .laneWithoutNormalSpill(2)
            .grace(Duration.ofSeconds(1L))
            .build();
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(
            engine(configuration, ComputeClock.system()));
        final CountDownLatch hotGate = new CountDownLatch(1);
        final CountDownLatch hotStarted = new CountDownLatch(1);
        final AtomicInteger hotDone = new AtomicInteger();
        final List<CompletableFuture<Boolean>> hot = new ArrayList<>();
        compute.start();
        try {
            // the first hot task occupies the only worker, the rest of the hot stream queues behind it
            hot.add(compute.submit("hot-consumer", ComputeTaskType.GENERAL, ComputePriority.NORMAL, () -> {
                hotStarted.countDown();
                hotGate.await(30L, TimeUnit.SECONDS);
                hotDone.incrementAndGet();
                return Boolean.TRUE;
            }));
            assertTrue(hotStarted.await(10L, TimeUnit.SECONDS), "the hot consumer never started");
            for (int index = 0; index < 256; index++) {
                hot.add(compute.submit("hot-consumer", ComputeTaskType.GENERAL, ComputePriority.NORMAL, () -> {
                    hotDone.incrementAndGet();
                    return Boolean.TRUE;
                }));
            }
            // the cold body reads the counter itself: a counter read after the future completes
            // would also count the hot tasks the worker ran while the completion was in flight
            final CompletableFuture<Integer> cold = compute.submit(
                "cold-consumer", ComputeTaskType.GENERAL, ComputePriority.NORMAL, hotDone::get);

            hotGate.countDown();
            final int hotBeforeCold = cold.get(10L, TimeUnit.SECONDS);

            assertTrue(hotBeforeCold >= 1, "the hot stream must actually have been running");
            assertTrue(hotBeforeCold <= 4,
                "the cold task waited behind " + hotBeforeCold + " of 256 hot tasks");

            for (final CompletableFuture<Boolean> future : hot) {
                assertEquals(Boolean.TRUE, future.get(10L, TimeUnit.SECONDS));
            }
        } finally {
            hotGate.countDown();
            compute.shutdown();
            assertTrue(compute.awaitTermination(Duration.ofSeconds(10L)));
        }
    }

    /**
     * Builds the pressure scenario: automatic pool, no NORMAL spill and no queued expiry, so the
     * backlog can only be relieved by growing the platform pool.
     *
     * @param clock engine clock the test drives
     * @return the engine, not started yet
     */
    private static ComputeEngineImpl pressureEngine(final EngineTestSupport.FakeClock clock) {
        final ComputeSettings configuration = settings()
            .autoWorkers(1, CEILING, Duration.ofSeconds(30L))
            .capacity(4_096)
            .adaptive(new ComputeSettings.Adaptive(1, -1, millis(100L), 5, 0.5d, 0.5d, 0.9d))
            .laneWithoutNormalSpill(LANE_PERMITS)
            .grace(Duration.ofSeconds(1L))
            .build();
        return engine(configuration, clock, CEILING);
    }

    /**
     * Drives idle windows until the pool sits on its floor.
     *
     * @param clock  clock the scheduler observes
     * @param engine engine under test
     */
    private static void driveToFloor(final EngineTestSupport.FakeClock clock, final ComputeEngineImpl engine) {
        for (int window = 0; window < 12 && engine.desiredWorkers() > 1; window++) {
            driveWindow(clock, engine);
        }
    }

    /**
     * Drives decision windows until the pool stops growing.
     *
     * @param clock   clock the scheduler observes
     * @param engine  engine under test
     * @param windows maximum number of windows to spend
     */
    private static void driveWindows(
        final EngineTestSupport.FakeClock clock,
        final ComputeEngineImpl engine,
        final int windows
    ) {
        for (int window = 0; window < windows; window++) {
            driveWindow(clock, engine);
        }
    }

    /**
     * Runs one decision window on the frozen clock: a clock tick, a queue/worker gauge sample and one
     * controller evaluation. That is exactly what the janitor and the adaptive timer do on their own
     * cadence, just without waiting for the wall clock.
     *
     * @param clock  clock the scheduler observes
     * @param engine engine under test
     */
    private static void driveWindow(final EngineTestSupport.FakeClock clock, final ComputeEngineImpl engine) {
        clock.advance(Duration.ofSeconds(1L));
        engine.sampleNow();
        engine.evaluateAdaptiveNow();
    }

    /**
     * A task body that blocks until the test releases it.
     *
     * @param release gate the test opens when it is done growing the pool
     * @return the task
     */
    private static ComputeTask<Integer> blocking(final CountDownLatch release) {
        return () -> {
            if (!release.await(30L, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the test never released the task");
            }
            return 1;
        };
    }
}
