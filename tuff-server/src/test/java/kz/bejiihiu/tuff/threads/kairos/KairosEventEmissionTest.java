package kz.bejiihiu.tuff.threads.kairos;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two edge events on the path that really emits them.
 *
 * <p>A recording implementation of {@link KairosEventRecorder} stands where JFR stands in production,
 * so the assertions cover the supervisor's call and its fields without starting a recording, waiting
 * for a dump, or parsing a file. The production recorder still hands the same records to the event
 * classes; only the sink differs.
 */
@Timeout(120)
class KairosEventEmissionTest {

    private final List<String> order = Collections.synchronizedList(new ArrayList<>());
    private final RecordingEventRecorder recorder = new RecordingEventRecorder();
    private final RecordingThreadFactory threads = new RecordingThreadFactory();
    private @Nullable KairosScheduler scheduler;

    @AfterEach
    void stopEverything() {
        if (this.scheduler != null) {
            this.scheduler.halt();
            assertTrue(this.scheduler.join(15_000L), "halt must stop every thread of the fund");
        }
        KairosGate.disarm();
    }

    @Test
    void aLeaseTimeoutRecordsTheWaitItsRegionAndThePeriod() throws Exception {
        final MutableNanoClock clock = new MutableNanoClock(System.nanoTime());
        KairosGate.arm(new KairosTuning(2, 5_000, 50, 20L));
        KairosGate.kernel(new KairosKernel(1, 0, 0, 3, 100));
        final KairosScheduler elastic = this.scheduler = new KairosScheduler(
            1, this.threads, tick -> ((RegionTick) tick).deadline(), KairosTickControl.none(), clock
        );
        elastic.recordEventsTo(this.recorder);

        final CountDownLatch done = new CountDownLatch(1);
        elastic.schedule(new RegionTick("late", clock.getAsLong() - millis(400L), this.order, done, 77L));
        elastic.start();

        assertTrue(done.await(5L, TimeUnit.SECONDS), "the late tick must run");
        assertTrue(this.recorder.awaitLease(5_000L), "a wait past the timeout must reach the recorder");

        final KairosEventRecorder.LeaseWait sample = this.recorder.leases().getFirst();
        assertEquals(77L, sample.queuedRegionId(), "the worst queued wait must name its region");
        assertTrue(sample.queuedNanos() >= millis(300L), "the measured wait must be carried: " + sample);
        assertEquals(millis(100L), sample.timeoutNanos(), "the event must carry the timeout it exceeded");
        assertEquals(1L, sample.grants());
        assertEquals(1L, sample.timeouts());
        assertTrue(sample.periodNanos() >= millis(50L), "the observed period must be carried: " + sample);
        assertEquals(1, sample.liveThreads());
    }

    @Test
    void anOverdueQueueRecordsTheOldestRegionAndTheObservedPeriod() throws Exception {
        final MutableNanoClock clock = new MutableNanoClock(System.nanoTime());
        KairosGate.arm(new KairosTuning(2, 5_000, 50, 20L));
        final KairosScheduler elastic = this.scheduler = new KairosScheduler(
            1, this.threads, tick -> ((RegionTick) tick).deadline(), KairosTickControl.none(), clock
        );
        elastic.recordEventsTo(this.recorder);

        final long base = clock.getAsLong();
        final CountDownLatch unused = new CountDownLatch(0);
        for (int index = 0; index < 3; ++index) {
            final RegionTick tick = new RegionTick("t" + index, base - millis(200L), this.order, unused, 77L);
            // two bodies own the permits, so the third really waits in the queue while the pass runs
            tick.runFor(millis(1_500L));
            elastic.schedule(tick);
        }
        elastic.start();

        assertTrue(this.recorder.awaitOverdue(5_000L), "an overdue queue must reach the recorder");

        final KairosEventRecorder.QueuedOverdue sample = this.recorder.overdue().getFirst();
        assertEquals(77L, sample.regionId(), "the oldest overdue tick must name its region");
        assertTrue(sample.overdueNanos() >= millis(190L), "the overdue age must be carried: " + sample);
        assertTrue(sample.overdueTicks() >= 1);
        assertEquals(2, sample.liveThreads());
        assertEquals(2, sample.maxThreads());
        assertTrue(sample.saturated(), "both runners are busy, so the fund is at its ceiling");
        assertEquals(millis(50L), sample.periodNanos(), "the seed period is what the first pass judges against");
    }

    private static long millis(final long value) {
        return TimeUnit.MILLISECONDS.toNanos(value);
    }

    /**
     * A tick that carries the two public fields the scheduler reads reflectively, like a region handle.
     */
    public static final class RegionTick extends FakeTick {

        /** Region object with the public {@code id} field the scheduler looks up. */
        public final Region region;

        RegionTick(
            final String label,
            final long deadline,
            final List<String> order,
            final CountDownLatch done,
            final long regionId
        ) {
            super(label, deadline, order, done);
            this.region = new Region(regionId);
        }
    }

    /**
     * Stand-in for Folia's region: the scheduler only needs a public {@code id}.
     */
    public static final class Region {

        /** Region id the scheduler copies into the event. */
        public final long id;

        Region(final long id) {
            this.id = id;
        }
    }

    /**
     * Keeps the exact records the supervisor hands over, without JFR.
     */
    private static final class RecordingEventRecorder implements KairosEventRecorder {

        private final List<LeaseWait> leases = Collections.synchronizedList(new ArrayList<>());
        private final List<QueuedOverdue> overdue = Collections.synchronizedList(new ArrayList<>());
        private final CountDownLatch leaseSeen = new CountDownLatch(1);
        private final CountDownLatch overdueSeen = new CountDownLatch(1);

        @Override
        public void leaseWait(final LeaseWait sample) {
            this.leases.add(sample);
            this.leaseSeen.countDown();
        }

        @Override
        public void queuedOverdue(final QueuedOverdue sample) {
            this.overdue.add(sample);
            this.overdueSeen.countDown();
        }

        List<LeaseWait> leases() {
            return List.copyOf(this.leases);
        }

        List<QueuedOverdue> overdue() {
            return List.copyOf(this.overdue);
        }

        boolean awaitLease(final long waitMillis) throws InterruptedException {
            return this.leaseSeen.await(waitMillis, TimeUnit.MILLISECONDS);
        }

        boolean awaitOverdue(final long waitMillis) throws InterruptedException {
            return this.overdueSeen.await(waitMillis, TimeUnit.MILLISECONDS);
        }
    }
}
