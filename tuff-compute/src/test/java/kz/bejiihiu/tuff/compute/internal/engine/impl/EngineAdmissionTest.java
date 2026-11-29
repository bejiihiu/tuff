package kz.bejiihiu.tuff.compute.internal.engine.impl;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.internal.spi.ComputeAdmissionPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves that the platform admission port is a real permit, not a bookkeeping call.
 *
 * <p>Each case starts one blocking task, then submits a second one and waits until the dispatcher
 * refused it. That refusal is the discriminating signal: the first task is still running and holds
 * the only permit, so a second start would have been a bug. The remaining assertions look at the peak
 * number of held permits and at the second future staying pending, then release the first task and
 * check that the permits balance. Nothing here sleeps for correctness: every wait is a latch the code
 * under test trips.
 */
@Timeout(60)
class EngineAdmissionTest {

    private static final Duration WAIT = Duration.ofSeconds(10L);

    @Test
    void thePlatformPoolNeverRunsMoreTasksThanTheAdmissionAllows() throws Exception {
        final Harness harness = start(2);
        try {
            final CountDownLatch release = new CountDownLatch(1);
            final CountDownLatch firstStarted = new CountDownLatch(1);
            final AtomicInteger secondStarts = new AtomicInteger();
            final CompletableFuture<Integer> first = harness.scheduler().submit(ComputePriority.NORMAL, () -> {
                firstStarted.countDown();
                release.await();
                return 1;
            });
            await(firstStarted, "the first platform task to start");
            final CompletableFuture<Integer> second = harness.scheduler().submit(ComputePriority.NORMAL, () -> {
                secondStarts.incrementAndGet();
                return 2;
            });

            await(harness.admission().refused, "the second claim to be refused by the admission cap");
            assertEquals(0, secondStarts.get(), "the second task must not start while the only permit is held");
            assertFalse(second.isDone(), "the second task has to stay queued, not fail");
            assertEquals(1, harness.admission().peakHeld(), "the dispatcher never held more than the granted permit");

            release.countDown();
            assertEquals(1, first.get(WAIT.toSeconds(), TimeUnit.SECONDS).intValue());
            assertEquals(2, second.get(WAIT.toSeconds(), TimeUnit.SECONDS).intValue());
            assertEquals(1, harness.admission().peakHeld(), "a released permit was not handed out twice");
            EngineTestSupport.awaitUntil(
                "both admission permits returned", WAIT, () -> harness.admission().held() == 0
            );
        } finally {
            harness.scheduler().shutdown(Duration.ZERO);
        }
    }

    @Test
    void theVirtualLaneHoldsAnAdmissionUnitToo() throws Exception {
        final Harness harness = start(2);
        try {
            final CountDownLatch release = new CountDownLatch(1);
            final CountDownLatch firstStarted = new CountDownLatch(1);
            final AtomicInteger secondStarts = new AtomicInteger();
            final CompletableFuture<Integer> first = harness.scheduler().submit(ComputePriority.LOW, () -> {
                firstStarted.countDown();
                release.await();
                return 1;
            });
            await(firstStarted, "the first virtual task to start");
            final CompletableFuture<Integer> second = harness.scheduler().submit(ComputePriority.LOW, () -> {
                secondStarts.incrementAndGet();
                return 2;
            });

            await(harness.admission().refused, "the second virtual claim to be refused by the admission cap");
            assertEquals(0, secondStarts.get(), "the lane must not start a task without a permit");
            assertFalse(second.isDone(), "the refused virtual task has to stay queued");
            assertEquals(1, harness.admission().peakHeld(), "the lane holds exactly one unit while the task runs");

            release.countDown();
            assertEquals(1, first.get(WAIT.toSeconds(), TimeUnit.SECONDS).intValue());
            assertEquals(2, second.get(WAIT.toSeconds(), TimeUnit.SECONDS).intValue());
            assertEquals(1, harness.admission().peakHeld(), "the lane never exceeded the cap after the release");
            EngineTestSupport.awaitUntil(
                "both admission permits returned", WAIT, () -> harness.admission().held() == 0
            );
        } finally {
            harness.scheduler().shutdown(Duration.ZERO);
        }
    }

    private static Harness start(final int workers) {
        final CountingAdmission admission = new CountingAdmission(1);
        final ComputeSettings settings = EngineTestSupport.settings()
            .fixedWorkers(workers)
            .grace(Duration.ofSeconds(1L))
            .build();
        final AsyncComputeScheduler scheduler = EngineTestSupport.scheduler(EngineTestSupport.engine(
            settings, new EngineTestSupport.FakeClock(), EngineTestSupport.PROCESSORS, 0, admission
        ));
        scheduler.start();
        return new Harness(admission, scheduler);
    }

    private static void await(final CountDownLatch latch, final String what) throws InterruptedException {
        assertTrue(latch.await(WAIT.toMillis(), TimeUnit.MILLISECONDS), "timed out waiting for " + what);
    }

    /**
     * One running scheduler with the admission double it was built with.
     *
     * @param admission the permit source the engine asks
     * @param scheduler the started engine
     */
    private record Harness(CountingAdmission admission, AsyncComputeScheduler scheduler) {
    }

    /**
     * Admission with a fixed number of permits, recording how many were ever held at once.
     */
    private static final class CountingAdmission implements ComputeAdmissionPort {

        private final int permits;
        private final AtomicInteger held = new AtomicInteger();
        private final AtomicInteger peak = new AtomicInteger();
        private final CountDownLatch refused = new CountDownLatch(1);

        private CountingAdmission(final int permits) {
            this.permits = permits;
        }

        @Override
        public boolean tryAcquire() {
            while (true) {
                final int current = this.held.get();
                if (current >= this.permits) {
                    this.refused.countDown();
                    return false;
                }
                if (this.held.compareAndSet(current, current + 1)) {
                    this.peak.accumulateAndGet(current + 1, Math::max);
                    return true;
                }
            }
        }

        @Override
        public void release() {
            this.held.decrementAndGet();
        }

        private int held() {
            return this.held.get();
        }

        private int peakHeld() {
            return this.peak.get();
        }
    }
}
