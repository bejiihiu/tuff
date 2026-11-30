package kz.bejiihiu.tuff.async.gen;

import ca.spottedleaf.concurrentutil.executor.PrioritisedExecutor;
import ca.spottedleaf.concurrentutil.util.Priority;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gates the rental adapter against a real compute engine and a recording Moonrise executor.
 *
 * <p>Every case here is one of the contracts the chunk system relies on: the body never runs inline,
 * a cancel returns {@code true} only when the body will never start, a refusal ends in Moonrise's
 * queue, and a dropped engine task comes back instead of disappearing.
 */
class RentedChunkExecutorTest {

    private static final int ENGINE_QUEUE_CAPACITY = 4096;

    private final List<AsyncComputeScheduler> engines = new ArrayList<>();
    private final List<RecordingExecutor> fallbacks = new ArrayList<>();

    @BeforeEach
    void openRental() {
        TuffChunkGen.openRental();
    }

    @AfterEach
    void stopEverything() {
        TuffChunkGen.openRental();
        for (final AsyncComputeScheduler engine : this.engines) {
            engine.shutdown(Duration.ZERO);
            await("engine terminated", Duration.ofSeconds(5L),
                () -> engine.state() == AsyncComputeScheduler.SchedulerState.TERMINATED);
        }
        for (final RecordingExecutor fallback : this.fallbacks) {
            fallback.stop();
        }
    }

    @Test
    void aTaskCancelledBeforeItIsQueuedNeverRuns() throws InterruptedException {
        final RecordingExecutor fallback = this.fallback("cancelled-before-queue");
        final RentedChunkExecutor adapter = this.adapter(fallback, this.engine(2), 2);
        final CountDownLatch bodyRan = new CountDownLatch(1);

        final PrioritisedExecutor.PrioritisedTask task =
            adapter.createTask(bodyRan::countDown);

        assertTrue(task.cancel(), "a task that never started must accept the cancel");
        assertFalse(task.queue(), "a cancelled task cannot be queued");
        assertFalse(bodyRan.await(150L, TimeUnit.MILLISECONDS), "the cancelled body ran anyway");
        assertEquals(1L, adapter.snapshot().cancelledBeforeStart());
        assertTrue(fallback.startedTaskIds().isEmpty());
    }

    @Test
    void aCancelAfterTheBodyStartedIsRefused() {
        final RecordingExecutor fallback = this.fallback("cancel-after-start");
        final RentedChunkExecutor adapter = this.adapter(fallback, this.engine(1), 1);
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        final PrioritisedExecutor.PrioritisedTask task = adapter.createTask(() -> {
            started.countDown();
            awaitLatch(release);
        });
        assertTrue(task.queue());
        assertTrue(awaitLatch(started, 5L), "the rented body never started");

        assertFalse(task.cancel(), "a started body owns the completion, so cancel must lose");
        release.countDown();
        assertEquals(0L, adapter.snapshot().cancelledBeforeStart());
    }

    @Test
    void cancelAndStartRaceHasExactlyOneWinner() throws Exception {
        final RecordingExecutor fallback = this.fallback("cancel-race");
        final RentedChunkExecutor adapter = this.adapter(fallback, this.engine(2), 2);
        final AtomicInteger bodyRuns = new AtomicInteger();

        for (int iteration = 0; iteration < 250; iteration++) {
            final PrioritisedExecutor.PrioritisedTask task =
                adapter.createTask(bodyRuns::incrementAndGet);
            final CountDownLatch ready = new CountDownLatch(1);
            final CountDownLatch go = new CountDownLatch(1);
            final boolean[] cancelled = new boolean[1];
            final boolean[] executed = new boolean[1];
            final Thread canceller = new Thread(() -> {
                ready.countDown();
                awaitLatch(go);
                cancelled[0] = task.cancel();
            }, "cancel-race-canceller");
            canceller.setDaemon(true);
            canceller.start();
            assertTrue(awaitLatch(ready, 5L));
            final Thread runner = new Thread(() -> {
                awaitLatch(go);
                executed[0] = task.execute();
            }, "cancel-race-runner");
            runner.setDaemon(true);
            runner.start();
            go.countDown();
            canceller.join(5_000L);
            runner.join(5_000L);

            assertTrue(cancelled[0] ^ executed[0],
                "iteration " + iteration + ": exactly one of cancel and execute wins");
            assertEquals(executed[0] ? 1 : 0, bodyRuns.get(),
                "iteration " + iteration + ": the body follows the winner");
            bodyRuns.set(0);
        }
        // every losing body path is counted, and none of them ever executed
        assertTrue(adapter.snapshot().cancelledBeforeStart() > 0L);
    }

    @Test
    void aRefusedSubmissionFallsBackToTheMoonriseQueue() {
        final RecordingExecutor fallback = this.fallback("refused");
        // one worker and a global queue of one: two running/queued blockers fill it, so the adapter's
        // submission is refused with QUEUE_FULL, which is the path the fallback exists for
        final AsyncComputeScheduler engine = this.engineWithCapacity(1, 1);
        final RentedChunkExecutor adapter = this.adapter(fallback, engine, 1);
        final CountDownLatch blockerStarted = new CountDownLatch(1);
        final CountDownLatch releaseBlockers = new CountDownLatch(1);
        final CountDownLatch ran = new CountDownLatch(1);
        try {
            engine.enqueue(this.blockingRequest("blocker-1", blockerStarted, releaseBlockers));
            assertTrue(awaitLatch(blockerStarted, 5L));
            // the worker holds blocker-1 and the queue holds blocker-2, so the one slot is gone
            engine.enqueue(this.blockingRequest("blocker-2", new CountDownLatch(0), releaseBlockers));

            final PrioritisedExecutor.PrioritisedTask task =
                adapter.createTask(ran::countDown);
            assertTrue(task.queue());
            assertTrue(awaitLatch(ran, 5L), "the body did not run on Moonrise's queue");

            final ChunkGenStats stats = adapter.snapshot();
            assertEquals(0L, stats.rented());
            assertEquals(1L, stats.rejected());
            assertEquals(1L, stats.degraded());
            assertEquals(1, fallback.startedTaskIds().size());
            assertTrue(fallback.startedThreads().getFirst().startsWith("refused-"));
        } finally {
            releaseBlockers.countDown();
        }
    }

    @Test
    void aTaskCancelledInTheEngineQueueIsRequeuedExactlyOnce() {
        final RecordingExecutor fallback = this.fallback("requeued");
        final AsyncComputeScheduler engine = this.engine(1);
        final RentedChunkExecutor adapter = this.adapter(fallback, engine, 1);
        final CountDownLatch blockerStarted = new CountDownLatch(1);
        final CountDownLatch releaseBlocker = new CountDownLatch(1);
        try {
            engine.enqueue(new ComputeRequest<>(
                ChunkGenPolicy.CONSUMER_ID,
                ComputeTaskType.CHUNK_GENERATION,
                ComputePriority.CRITICAL,
                () -> {
                    blockerStarted.countDown();
                    awaitLatch(releaseBlocker);
                    return Boolean.TRUE;
                },
                "blocker"
            ));
            assertTrue(awaitLatch(blockerStarted, 5L));

            final CountDownLatch ran = new CountDownLatch(1);
            final AtomicInteger runs = new AtomicInteger();
            final PrioritisedExecutor.PrioritisedTask task = adapter.createTask(() -> {
                runs.incrementAndGet();
                ran.countDown();
            });
            assertTrue(task.queue());
            assertEquals(1L, adapter.snapshot().rented());

            // the engine drops everything that is still queued, which is exactly what a compute
            // shutdown does; the stage chain must not end there
            engine.shutdown(Duration.ZERO);
            assertTrue(awaitLatch(ran, 5L), "the dropped task was not handed back to Moonrise");
            assertEquals(1, runs.get(), "the requeued body ran more than once");
            assertEquals(1, fallback.startedTaskIds().size());
            assertTrue(adapter.snapshot().degraded() >= 1L);
        } finally {
            releaseBlocker.countDown();
        }
    }

    @Test
    void areaTasksStayOnTheMoonriseQueue() {
        final RecordingExecutor fallback = this.fallback("area");
        final RentedChunkExecutor adapter = this.adapter(fallback, this.engine(2), 2);
        final CountDownLatch ran = new CountDownLatch(1);

        final PrioritisedExecutor.PrioritisedTask task =
            adapter.createTask(ran::countDown, Priority.HIGH, 1L, 7L);
        assertTrue(task.queue());
        assertTrue(awaitLatch(ran, 5L));

        assertEquals(0L, adapter.snapshot().rented(), "an area task must never be rented");
        assertEquals(1L, adapter.snapshot().fallback());
        assertEquals(1, fallback.startedTaskIds().size());
    }

    @Test
    void isActiveCoversRentedBodies() {
        final RecordingExecutor fallback = this.fallback("active");
        final RentedChunkExecutor adapter = this.adapter(fallback, this.engine(1), 1);
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        final PrioritisedExecutor.PrioritisedTask task = adapter.createTask(() -> {
            started.countDown();
            awaitLatch(release);
        });
        assertTrue(task.queue());
        assertTrue(awaitLatch(started, 5L));

        adapter.halt();
        assertTrue(adapter.isActive(), "a rented body that is still writing its chunk keeps the executor active");
        release.countDown();
        assertTrue(await("drained", Duration.ofSeconds(5L), () -> !adapter.isActive()));
    }

    @Test
    void subOrderIsGlobalAndMonotone() {
        final RentedChunkExecutor first = this.adapter(this.fallback("sub-a"), this.engine(2), 2);
        final RentedChunkExecutor second = this.adapter(this.fallback("sub-b"), this.engine(2), 2);

        final long a = first.createTask(() -> {
        }).getSubOrder();
        final long b = second.createTask(() -> {
        }).getSubOrder();
        final long c = first.createTask(() -> {
        }).getSubOrder();

        assertTrue(a < b, "sub-orders from two adapters must share one counter");
        assertTrue(b < c, "sub-orders must keep growing");
    }

    @Test
    void aPriorityRaiseMovesTheQueuedComputeTask() {
        final RecordingExecutor fallback = this.fallback("priority");
        final AsyncComputeScheduler engine = this.engine(1);
        final RentedChunkExecutor adapter = this.adapter(fallback, engine, 1);
        final CountDownLatch blockerStarted = new CountDownLatch(1);
        final CountDownLatch releaseBlocker = new CountDownLatch(1);
        try {
            engine.enqueue(new ComputeRequest<>(
                ChunkGenPolicy.CONSUMER_ID,
                ComputeTaskType.CHUNK_GENERATION,
                ComputePriority.CRITICAL,
                () -> {
                    blockerStarted.countDown();
                    awaitLatch(releaseBlocker);
                    return Boolean.TRUE;
                },
                "blocker"
            ));
            assertTrue(awaitLatch(blockerStarted, 5L));

            final PrioritisedExecutor.PrioritisedTask task =
                adapter.createTask(() -> {
                });
            assertTrue(task.queue());

            assertTrue(task.raisePriority(Priority.BLOCKING), "a queued task can be raised");
            assertEquals(Priority.BLOCKING, task.getPriority());
            assertEquals(1L, adapter.snapshot().priorityMoves());
            assertFalse(task.raisePriority(Priority.BLOCKING), "already at that level");
            assertTrue(task.lowerPriority(Priority.NORMAL));
            assertEquals(2L, adapter.snapshot().priorityMoves());
            assertFalse(task.setPriority(Priority.NORMAL), "already at that level");
        } finally {
            releaseBlocker.countDown();
        }
    }

    @Test
    void aStartedTaskRejectsPriorityChanges() {
        final RecordingExecutor fallback = this.fallback("priority-started");
        final RentedChunkExecutor adapter = this.adapter(fallback, this.engine(1), 1);
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        final PrioritisedExecutor.PrioritisedTask task = adapter.createTask(() -> {
            started.countDown();
            awaitLatch(release);
        });
        assertTrue(task.queue());
        assertTrue(awaitLatch(started, 5L));

        assertFalse(task.setPriority(Priority.BLOCKING));
        assertEquals(Priority.COMPLETING, task.getPriority());
        assertNull(task.getPriorityState());
        release.countDown();
    }

    @Test
    void aMissingEngineFallsBackInsteadOfBlocking() {
        final RecordingExecutor fallback = this.fallback("no-engine");
        final RentedChunkExecutor adapter = new RentedChunkExecutor(
            ChunkGenPolicy.defaults(),
            fallback,
            fallback::halt,
            fallback::isActive,
            "no-engine",
            () -> null,
            () -> 2
        );
        final CountDownLatch ran = new CountDownLatch(1);
        final PrioritisedExecutor.PrioritisedTask task =
            adapter.createTask(ran::countDown);
        assertTrue(task.queue());
        assertTrue(awaitLatch(ran, 5L));
        assertEquals(0L, adapter.snapshot().rented());
        assertEquals(1L, adapter.snapshot().fallback());
    }

    @Test
    void theThousandChunkGateHasNoDuplicatesAndNoMissingChunks() {
        final RecordingExecutor fallback = this.fallback("gate");
        final RentedChunkExecutor adapter = this.adapter(fallback, this.engine(4), 4);
        final int chunks = 1_000;
        final Map<Integer, AtomicInteger> runs = new ConcurrentHashMap<>();
        final CountDownLatch done = new CountDownLatch(chunks);

        for (int chunk = 0; chunk < chunks; chunk++) {
            final int index = chunk;
            final PrioritisedExecutor.PrioritisedTask task =
                adapter.createTask(() -> {
                    runs.computeIfAbsent(index, key -> new AtomicInteger()).incrementAndGet();
                    Thread.onSpinWait();
                    done.countDown();
                });
            assertTrue(task.queue());
        }
        assertTrue(awaitLatch(done, 30L), "the gate did not finish all chunk bodies");
        assertTrue(await("engine drained", Duration.ofSeconds(10L),
            () -> adapter.snapshot().active() == 0 && adapter.snapshot().queued() == 0));

        assertEquals(chunks, runs.size(), "some chunk bodies never ran");
        assertEquals(0L, runs.values().stream().filter(count -> count.get() != 1).count(),
            "some chunk bodies ran twice");
        final ChunkGenStats stats = adapter.snapshot();
        assertEquals(chunks, stats.rented(), "the gate did not rent the bodies");
        assertEquals(0L, stats.fallback(), "a healthy pool must not fall back");
        assertEquals(0L, stats.cancelledBeforeStart());
        assertEquals(0L, stats.startedAfterCancel());
        assertTrue(fallback.startedTaskIds().isEmpty(), "nothing should have run on Moonrise's pool");
    }

    @Test
    void theRentalAddsNoWorkersAndNoSecondGrant() {
        final RecordingExecutor fallback = this.fallback("no-new-workers");
        final AsyncComputeScheduler engine = this.engine(2);
        final RentedChunkExecutor adapter = this.adapter(fallback, engine, 2);
        // warm the pool first: a fixed pool spawns its workers lazily, and this test is about the
        // rental not adding any, not about the pool's own first start
        final CountDownLatch warm = new CountDownLatch(1);
        assertTrue(adapter.createTask(warm::countDown).queue());
        assertTrue(awaitLatch(warm, 5L));
        final int workersBefore = engine.metrics().totalWorkers();
        final int peakBefore = engine.metrics().peakWorkers();
        final int capacityBefore = engine.metrics().queueCapacity();
        final long rentedBefore = adapter.snapshot().rented();

        final CountDownLatch done = new CountDownLatch(64);
        for (int task = 0; task < 64; task++) {
            assertTrue(adapter.createTask(done::countDown).queue());
        }
        assertTrue(awaitLatch(done, 20L));
        assertTrue(await("drained", Duration.ofSeconds(10L), () -> adapter.snapshot().active() == 0));

        // the rented bodies are consumer slots inside the existing pool, not a pool of their own:
        // no worker is created, the peak does not move and the global queue capacity is untouched
        assertEquals(workersBefore, engine.metrics().totalWorkers());
        assertEquals(peakBefore, engine.metrics().peakWorkers());
        assertEquals(capacityBefore, engine.metrics().queueCapacity());
        assertEquals(rentedBefore + 64L, adapter.snapshot().rented());
        assertEquals(0L, adapter.snapshot().fallback());
        assertTrue(fallback.startedTaskIds().isEmpty());
        // the limit the report prints is the consumer's resolved absolute limit, so the number an
        // operator reads is the same one the engine enforces
        assertEquals(2, adapter.snapshot().limit(), "the automatic limit follows the Moonrise worker count");
    }

    /**
     * Creates an engine and remembers it for the teardown.
     *
     * @param workers worker count
     * @return a started engine
     */
    private AsyncComputeScheduler engine(final int workers) {
        return this.engine(workers, Map.of());
    }

    private AsyncComputeScheduler engine(final int workers, final Map<String, ConsumerPolicy> overrides) {
        return this.engineWithCapacity(workers, ENGINE_QUEUE_CAPACITY, overrides);
    }

    private AsyncComputeScheduler engineWithCapacity(final int workers, final int capacity) {
        return this.engineWithCapacity(workers, capacity, Map.of());
    }

    private AsyncComputeScheduler engineWithCapacity(
        final int workers,
        final int capacity,
        final Map<String, ConsumerPolicy> overrides
    ) {
        final AsyncComputeScheduler scheduler = ComputeSchedulers.create(
            settings(workers, capacity, overrides),
            ComputeClock.system(),
            workers
        );
        scheduler.start();
        this.engines.add(scheduler);
        return scheduler;
    }

    /**
     * Creates a recording Moonrise executor and remembers it for the teardown.
     *
     * @param name label and thread prefix
     * @return the executor
     */
    private RecordingExecutor fallback(final String name) {
        final RecordingExecutor executor = new RecordingExecutor(2, name);
        this.fallbacks.add(executor);
        return executor;
    }

    private RentedChunkExecutor adapter(
        final RecordingExecutor fallback,
        final AsyncComputeScheduler engine,
        final int workers
    ) {
        return new RentedChunkExecutor(
            ChunkGenPolicy.defaults(),
            fallback,
            fallback::halt,
            fallback::isActive,
            "test",
            () -> engine,
            () -> workers
        );
    }

    private ComputeRequest<Boolean> blockingRequest(
        final String label,
        final CountDownLatch started,
        final CountDownLatch release
    ) {
        return new ComputeRequest<>(
            ChunkGenPolicy.CONSUMER_ID,
            ComputeTaskType.CHUNK_GENERATION,
            ComputePriority.CRITICAL,
            () -> {
                started.countDown();
                awaitLatch(release);
                return Boolean.TRUE;
            },
            label
        );
    }

    private static ComputeSettings settings(
        final int workers,
        final int capacity,
        final Map<String, ConsumerPolicy> overrides
    ) {
        return new ComputeSettings(
            new ComputeSettings.Workers(workers, 1, workers, Duration.ofSeconds(30), "rent-worker"),
            new ComputeSettings.QueueSettings(capacity, OverflowPolicy.REJECT),
            ComputeSettings.Scheduling.defaults(),
            new ComputeSettings.Consumers(ConsumerPolicy.absolute(8), overrides, true),
            new ComputeSettings.Metrics(false, Duration.ofSeconds(10), Duration.ofMillis(20)),
            new ComputeSettings.Adaptive(workers, workers, Duration.ofHours(1L), 1_000, 0.1d, 0.5d, 0.9d),
            new ComputeSettings.Lanes(new ComputeSettings.Lanes.Virtual(4, Duration.ofHours(1L), 0)),
            Duration.ofSeconds(2L)
        );
    }

    private static boolean awaitLatch(final CountDownLatch latch, final long seconds) {
        try {
            return latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void awaitLatch(final CountDownLatch latch) {
        awaitLatch(latch, 30L);
    }

    private static boolean await(final String what, final Duration timeout, final BooleanSupplier condition) {
        final long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
        }
        return condition.getAsBoolean();
    }
}
