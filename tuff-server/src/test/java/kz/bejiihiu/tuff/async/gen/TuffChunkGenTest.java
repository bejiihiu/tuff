package kz.bejiihiu.tuff.async.gen;

import ca.spottedleaf.concurrentutil.executor.PrioritisedExecutor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeRequest;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.OverflowPolicy;
import kz.bejiihiu.tuff.compute.internal.engine.impl.ComputeSchedulers;
import kz.bejiihiu.tuff.compute.internal.util.ComputeClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gates the process wide half of the rental: the live registry, the close flag and the drain the
 * shutdown hook calls before the compute engine stops.
 */
class TuffChunkGenTest {

    private static final int ENGINE_QUEUE_CAPACITY = 4096;

    private final RecordingExecutor fallback = new RecordingExecutor(2, "tuff-gen-drain");
    private final List<AsyncComputeScheduler> engines = new ArrayList<>();
    private RentedChunkExecutor adapter;

    @BeforeEach
    void openRental() {
        TuffChunkGen.openRental();
    }

    @AfterEach
    void cleanUp() {
        TuffChunkGen.openRental();
        if (this.adapter != null) {
            this.adapter.halt();
        }
        for (final AsyncComputeScheduler engine : this.engines) {
            engine.shutdown(Duration.ZERO);
        }
        this.fallback.stop();
    }

    @Test
    void closeRentalRefusesEveryLaterRental() {
        this.adapter = this.adapter();
        assertFalse(TuffChunkGen.rentalClosed());
        assertTrue(TuffChunkGen.closeRental());
        assertFalse(TuffChunkGen.closeRental(), "closing twice is not an error, it just has no effect");
        assertTrue(TuffChunkGen.rentalClosed());
        assertFalse(this.adapter.canRent(), "a closed rental must not accept new rented work");
    }

    @Test
    void theDrainWaitsForARunningBodyAndReportsTheGap() throws Exception {
        this.adapter = this.adapter();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final PrioritisedExecutor.PrioritisedTask task =
            this.adapter.createTask(() -> {
                started.countDown();
                try {
                    release.await(5L, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
        assertTrue(task.queue());
        assertTrue(started.await(5L, TimeUnit.SECONDS));

        assertFalse(TuffChunkGen.awaitRentalDrain(Duration.ofMillis(50L)),
            "a body that is still running must make the drain report it did not finish");

        release.countDown();
        assertTrue(TuffChunkGen.awaitRentalDrain(Duration.ofSeconds(5L)));
        assertTrue(TuffChunkGen.rentalClosed());
    }

    @Test
    void aHealthyPoolRunsEveryAcceptedStageBeforeTheDrainReturns() {
        this.adapter = this.adapter(this.engine(1));
        final int stages = 32;
        final AtomicInteger runs = new AtomicInteger();
        for (int stage = 0; stage < stages; stage++) {
            assertTrue(this.adapter.createTask(runs::incrementAndGet).queue());
        }

        assertTrue(TuffChunkGen.awaitRentalDrain(Duration.ofSeconds(10L)),
            "an unblocked pool has to finish the accepted stages inside the drain");
        assertEquals(stages, runs.get(), "the drain returned while accepted stages were still queued");
        assertEquals(0, this.adapter.accepted(), "the engine queue must be empty when the drain says so");
        assertEquals(0L, this.adapter.snapshot().fallback(), "a healthy pool must not need the hand-back");
        assertTrue(this.fallback.startedTaskIds().isEmpty());
    }

    @Test
    void theDrainHandsAnAcceptedBacklogBackToMoonriseInsteadOfDroppingIt() {
        final AsyncComputeScheduler engine = this.engine(1);
        this.adapter = this.adapter(engine);
        final CountDownLatch blockerStarted = new CountDownLatch(1);
        final CountDownLatch releaseBlocker = new CountDownLatch(1);
        try {
            // the only worker is busy, so every stage the adapter accepts stays in the engine queue
            engine.enqueue(new ComputeRequest<>(
                ChunkGenPolicy.CONSUMER_ID,
                ComputeTaskType.CHUNK_GENERATION,
                ComputePriority.CRITICAL,
                () -> {
                    blockerStarted.countDown();
                    try {
                        releaseBlocker.await(30L, TimeUnit.SECONDS);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    return Boolean.TRUE;
                },
                "drain-blocker"
            ));
            assertTrue(awaitLatch(blockerStarted), "the engine worker never picked up the blocker");

            final int stages = 8;
            final Map<Integer, AtomicInteger> runs = new ConcurrentHashMap<>();
            final CountDownLatch allRan = new CountDownLatch(stages);
            for (int stage = 0; stage < stages; stage++) {
                final int index = stage;
                assertTrue(this.adapter.createTask(() -> {
                    runs.computeIfAbsent(index, key -> new AtomicInteger()).incrementAndGet();
                    allRan.countDown();
                }).queue());
            }
            assertEquals(stages, this.adapter.accepted(), "every stage must be accepted and still waiting");

            assertTrue(TuffChunkGen.awaitRentalDrain(Duration.ofMillis(200L)),
                "the backlog left the rental by the time the drain returned");
            assertEquals(0, this.adapter.accepted(), "handed-back work must leave the engine queue");
            assertTrue(awaitLatch(allRan), "a handed-back stage never ran on Moonrise's queue");

            assertEquals(stages, runs.size(), "a stage vanished");
            assertEquals(0L, runs.values().stream().filter(count -> count.get() != 1).count(),
                "a handed-back stage ran twice");
            assertEquals(stages, this.fallback.startedTaskIds().size(),
                "every handed-back stage must run on Moonrise, not on the stopped rental");
            assertTrue(this.adapter.snapshot().degraded() >= stages, "the hand-back has to be reported");
        } finally {
            releaseBlocker.countDown();
        }
    }

    @Test
    void theSnapshotAggregatesEveryLiveAdapter() {
        this.adapter = this.adapter();
        final ChunkGenStats empty = TuffChunkGen.snapshot();
        assertEquals(1, empty.worlds());
        assertEquals(0L, empty.rented());

        final PrioritisedExecutor.PrioritisedTask task =
            this.adapter.createTask(() -> {
            });
        assertTrue(task.queue());
        assertTrue(this.await(() -> this.adapter.snapshot().fallback() == 1L));
    }

    @Test
    void aClosedRentalStillRunsTheBodyOnMoonrisesQueue() throws Exception {
        this.adapter = this.adapter();
        TuffChunkGen.closeRental();
        final CountDownLatch ran = new CountDownLatch(1);
        final PrioritisedExecutor.PrioritisedTask task =
            this.adapter.createTask(ran::countDown);
        assertTrue(task.queue());
        assertTrue(ran.await(5L, TimeUnit.SECONDS), "the fallback has to run the body once the rental is closed");
        assertEquals(0L, this.adapter.snapshot().rented());
        assertEquals(1L, this.adapter.snapshot().fallback());
    }

    @Test
    void theReportSaysWhenNothingWasRented() {
        final List<String> lines = ChunkGenReport.overview(ChunkGenStats.empty());
        assertEquals(3, lines.size());
        assertTrue(lines.get(0).contains("rented 0/0"));
        assertTrue(lines.get(2).contains("nothing rented yet"));
    }

    @Test
    void theReportTellsARefusalApartFromNeverAsking() {
        final ChunkGenStats refused = new ChunkGenStats(1, 4, 0, 0, 0L, 0L, 3L, 3L, 0L, 0L, 0L);
        assertTrue(ChunkGenReport.overview(refused).get(2).contains("3 submission(s) refused"),
            "a refused stage has to say the rental was asked, unlike a server that never generated");

        final ChunkGenStats areaOnly = new ChunkGenStats(1, 4, 0, 0, 0L, 5L, 0L, 0L, 0L, 0L, 0L);
        assertTrue(ChunkGenReport.overview(areaOnly).get(2).contains("every stage so far stays on Moonrise"),
            "area stages never reach the rental, so they are not a refusal");
    }

    private RentedChunkExecutor adapter() {
        return this.adapter(null);
    }

    private RentedChunkExecutor adapter(final AsyncComputeScheduler engine) {
        final RentedChunkExecutor created = new RentedChunkExecutor(
            ChunkGenPolicy.defaults(),
            this.fallback,
            this.fallback::halt,
            this.fallback::isActive,
            "drain-world",
            () -> engine,
            () -> 2
        );
        TuffChunkGen.register(created);
        return created;
    }

    private AsyncComputeScheduler engine(final int workers) {
        final AsyncComputeScheduler scheduler = ComputeSchedulers.create(
            settings(workers),
            ComputeClock.system(),
            workers
        );
        scheduler.start();
        this.engines.add(scheduler);
        return scheduler;
    }

    private static ComputeSettings settings(final int workers) {
        return new ComputeSettings(
            new ComputeSettings.Workers(workers, 1, workers, Duration.ofSeconds(30), "drain-worker"),
            new ComputeSettings.QueueSettings(ENGINE_QUEUE_CAPACITY, OverflowPolicy.REJECT),
            ComputeSettings.Scheduling.defaults(),
            new ComputeSettings.Consumers(ConsumerPolicy.absolute(8), Map.of(), true),
            new ComputeSettings.Metrics(false, Duration.ofSeconds(10), Duration.ofMillis(20)),
            new ComputeSettings.Adaptive(workers, workers, Duration.ofHours(1L), 1_000, 0.1d, 0.5d, 0.9d),
            new ComputeSettings.Lanes(new ComputeSettings.Lanes.Virtual(4, Duration.ofHours(1L), 0)),
            Duration.ofSeconds(2L)
        );
    }

    private static boolean awaitLatch(final CountDownLatch latch) {
        try {
            return latch.await(5L, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean await(final BooleanSupplier condition) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
        }
        return condition.getAsBoolean();
    }
}
