package kz.bejiihiu.tuff.compute.internal.engine.impl;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeRequest;
import kz.bejiihiu.tuff.compute.ComputeTask;
import kz.bejiihiu.tuff.compute.ComputeTaskHandle;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gates {@code ComputeTaskHandle#setPriority} against the real engine: the move has to change the
 * dispatch order without touching the submission timestamp or the measured queue wait.
 *
 * <p>One worker and a lane that cannot spill NORMAL work, so the only thing that can reorder the two
 * bodies is the priority move itself.
 */
class ComputeTaskHandlePriorityTest {

    @Test
    void aMovedTaskStartsBeforeTheTaskThatWasQueuedBeforeIt() throws Exception {
        final AsyncComputeScheduler scheduler = this.scheduler();
        final CountDownLatch blockerStarted = new CountDownLatch(1);
        final CountDownLatch releaseBlocker = new CountDownLatch(1);
        final ConcurrentLinkedQueue<String> order = new ConcurrentLinkedQueue<>();
        try {
            scheduler.enqueue(this.request("blocker", () -> {
                blockerStarted.countDown();
                await(releaseBlocker);
                order.add("blocker");
                return Boolean.TRUE;
            }));
            assertTrue(blockerStarted.await(5L, TimeUnit.SECONDS), "the single worker never started the blocker");

            final ComputeTaskHandle<Boolean> first = scheduler.enqueue(this.request("first", () -> {
                order.add("first");
                return Boolean.TRUE;
            }));
            final ComputeTaskHandle<Boolean> second = scheduler.enqueue(this.request("second", () -> {
                order.add("second");
                return Boolean.TRUE;
            }));
            final Instant submitted = second.submittedAt();

            assertTrue(second.setPriority(ComputePriority.CRITICAL), "the queued task should have moved");
            assertEquals(ComputePriority.CRITICAL, second.priority());
            assertEquals(submitted, second.submittedAt(), "a move never re-stamps the submission");

            releaseBlocker.countDown();
            first.future().get(5L, TimeUnit.SECONDS);
            second.future().get(5L, TimeUnit.SECONDS);

            assertEquals(List.of("blocker", "second", "first"), List.copyOf(order));
        } finally {
            releaseBlocker.countDown();
            scheduler.shutdown(Duration.ofSeconds(1L));
            assertTrue(scheduler.awaitTermination(Duration.ofSeconds(5L)));
        }
    }

    @Test
    void aTaskThatAlreadyStartedCannotBeMoved() throws Exception {
        final AsyncComputeScheduler scheduler = this.scheduler();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final ComputeTaskHandle<Boolean> handle = scheduler.enqueue(this.request("long", () -> {
                started.countDown();
                await(release);
                return Boolean.TRUE;
            }));
            assertTrue(started.await(5L, TimeUnit.SECONDS));

            assertFalse(handle.setPriority(ComputePriority.LOW), "a running task keeps the level it was claimed with");
            assertEquals(ComputePriority.NORMAL, handle.priority());
            assertFalse(handle.isDone());

            release.countDown();
            assertTrue(handle.future().get(5L, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            scheduler.shutdown(Duration.ofSeconds(1L));
            assertTrue(scheduler.awaitTermination(Duration.ofSeconds(5L)));
        }
    }

    @Test
    void raiseAndLowerFollowThePrioritisedExecutorContract() throws Exception {
        final AsyncComputeScheduler scheduler = this.scheduler();
        final CountDownLatch blockerStarted = new CountDownLatch(1);
        final CountDownLatch releaseBlocker = new CountDownLatch(1);
        try {
            scheduler.enqueue(this.request("blocker", () -> {
                blockerStarted.countDown();
                await(releaseBlocker);
                return Boolean.TRUE;
            }));
            assertTrue(blockerStarted.await(5L, TimeUnit.SECONDS));

            final ComputeTaskHandle<Boolean> handle = scheduler.enqueue(this.request("task", () -> Boolean.TRUE));

            assertFalse(handle.raisePriority(ComputePriority.NORMAL), "already at NORMAL");
            assertFalse(handle.lowerPriority(ComputePriority.HIGH), "HIGH is not lower than NORMAL");
            assertTrue(handle.raisePriority(ComputePriority.HIGH));
            assertFalse(handle.raisePriority(ComputePriority.HIGH), "already at HIGH");
            assertTrue(handle.lowerPriority(ComputePriority.NORMAL));
            assertFalse(handle.lowerPriority(ComputePriority.CRITICAL), "CRITICAL is not lower than NORMAL");

            releaseBlocker.countDown();
            assertTrue(handle.future().get(5L, TimeUnit.SECONDS));
        } finally {
            releaseBlocker.countDown();
            scheduler.shutdown(Duration.ofSeconds(1L));
            assertTrue(scheduler.awaitTermination(Duration.ofSeconds(5L)));
        }
    }

    @Test
    void aCancelledTaskKeepsItsLevel() {
        final AsyncComputeScheduler scheduler = this.scheduler();
        try {
            final ComputeTaskHandle<Boolean> handle = scheduler.enqueue(this.request("cancelled", () -> Boolean.TRUE));
            assertTrue(handle.cancel());
            assertFalse(handle.setPriority(ComputePriority.CRITICAL));
            assertEquals(ComputePriority.NORMAL, handle.priority());
        } finally {
            scheduler.shutdown(Duration.ofSeconds(1L));
        }
    }

    private AsyncComputeScheduler scheduler() {
        final AsyncComputeScheduler scheduler = ComputeSchedulers.create(
            EngineTestSupport.settings()
                .fixedWorkers(1)
                .defaultPolicy(ConsumerPolicy.absolute(4))
                .laneWithoutNormalSpill(2)
                .capacity(32)
                .build(),
            new EngineTestSupport.FakeClock(),
            1
        );
        scheduler.start();
        return scheduler;
    }

    private ComputeRequest<Boolean> request(final String label, final ComputeTask<Boolean> body) {
        return new ComputeRequest<>(
            AsyncComputeScheduler.DEFAULT_CONSUMER_ID,
            ComputeTaskType.GENERAL,
            ComputePriority.NORMAL,
            body,
            label
        );
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await(5L, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
