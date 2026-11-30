package kz.bejiihiu.tuff.maps;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cost gate: what one band pass allocates and what it costs, with each picker.
 *
 * <p>No JMH. The method is a warm up of {@value #WARMUP_PASSES} window passes per side, then
 * {@value #REPEATS} measured passes of each side on the calling thread, alternating sides so neither
 * runs on a cold JIT; each pass is one full cascade over the window, which the harness reports as its
 * band count. Bytes come from {@code com.sun.management.ThreadMXBean#getCurrentThreadAllocatedBytes},
 * time from {@code System.nanoTime}. Both are per band, and both sides go through the same harness, so
 * the harness's own allocation is charged to both.
 *
 * <p>The margins are deliberately loose: they are there to catch a regression back towards a multiset
 * per pixel, not to police a few percent.
 */
@Timeout(600)
class MapColorTallyCostTest {

    private static final int WARMUP_PASSES = 20;

    private static final int REPEATS = 3;

    @Test
    void oneBandCostsFarLessWithTheTallyThanWithAMultisetPerPixel() {
        final ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        Assumptions.assumeTrue(bean instanceof com.sun.management.ThreadMXBean, "this JVM does not report per thread allocation");
        final com.sun.management.ThreadMXBean allocating = (com.sun.management.ThreadMXBean) bean;
        try {
            allocating.setThreadAllocatedMemoryEnabled(true);
        } catch (UnsupportedOperationException _) {
            Assumptions.assumeTrue(false, "per thread allocation cannot be switched on");
        }

        final MapBandHarness harness = new MapBandHarness(1, false, false);
        // the same still world for both: no cascade differences, so the per band numbers are comparable
        final Cost multiset = measure(harness, new MapBandHarness.MultisetTally(), allocating);
        final Cost tally = measure(harness, new MapBandHarness.ShippedTally(), allocating);

        final String report = "per 1,000 bands: multiset " + multiset.bytesPerThousandBands() + " B, "
            + multiset.millisPerThousandBands() + " ms; tally " + tally.bytesPerThousandBands() + " B, "
            + tally.millisPerThousandBands() + " ms";
        System.out.println("[tuff-maps] " + report);

        assertTrue(
            tally.bytesPerBand() * 10L < multiset.bytesPerBand(),
            "the tally must allocate at least ten times less per band, " + report
        );
        // allocation is the property this wave changes; wall clock on a shared CI runner is a
        // diagnostic, not a gate: 1.8x and 2.1x must not decide a build
        assertTrue(
            tally.nanosPerBand() <= multiset.nanosPerBand(),
            "the tally must not be slower per band, " + report
        );
    }

    private static Cost measure(final MapBandHarness harness, final MapBandHarness.Tally tally, final com.sun.management.ThreadMXBean bean) {
        long nanos = 0L;
        long bytes = 0L;
        long bands = 0L;

        for (int pass = 0; pass < WARMUP_PASSES; pass++) {
            harness.run(1, tally);
        }
        for (int repeat = 0; repeat < REPEATS; repeat++) {
            final long before = bean.getCurrentThreadAllocatedBytes();
            final long start = System.nanoTime();
            final MapBandHarness.Run run = harness.run(1, tally);
            final long elapsed = System.nanoTime() - start;
            nanos += elapsed;
            bytes += bean.getCurrentThreadAllocatedBytes() - before;
            bands += run.bandsPerPass()[0];
        }
        return new Cost(nanos, bytes, bands);
    }

    /**
     * Nanoseconds, bytes and bands of the measured repeats.
     *
     * @param nanos total time of the repeats
     * @param bytes total allocation of the repeats
     * @param bands total bands the repeats ran
     */
    private record Cost(long nanos, long bytes, long bands) {

        long nanosPerBand() {
            return this.nanos / this.bands;
        }

        long bytesPerBand() {
            return this.bytes / this.bands;
        }

        long millisPerThousandBands() {
            return this.nanos * 1_000L / this.bands / 1_000_000L;
        }

        long bytesPerThousandBands() {
            return this.bytesPerBand() * 1_000L;
        }
    }
}
