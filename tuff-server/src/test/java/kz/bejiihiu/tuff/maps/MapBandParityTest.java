package kz.bejiihiu.tuff.maps;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The band gate: sixteen updates over a deterministic world must write the same colours, pass by pass,
 * and the {@code foundConsecutiveChanges} cascade must fire in the same places.
 *
 * <p>Sixteen updates are one full cover of the 128 by 128 image, because one update only paints the bands
 * whose index matches the holder's step. The cascade is the other half of the gate: when a band changes a
 * pixel, the next band runs in the same update whatever the step is, so a band result that differs by a
 * single colour would move the whole rest of the window. The run is compared after every pass, not only
 * at the end, so a difference that heals itself later still fails.
 */
@Timeout(600)
class MapBandParityTest {

    @Test
    void sixteenPassesOverAStillWorldAreIdentical() {
        final MapBandHarness harness = new MapBandHarness(1, false, false);
        final MapBandHarness.Run reference = harness.run(16, new MapBandHarness.MultisetTally());
        final MapBandHarness.Run candidate = harness.run(16, new MapBandHarness.ShippedTally());

        assertSameRun(reference, candidate, "still world, scale 1");

        // the first pass writes over an empty image, so every band changes a pixel and the cascade covers
        // the whole window; from the second pass nothing changes and only the step's bands run
        assertTrue(reference.bandsPerPass()[0] > 128, "pass 0 must cascade, got " + reference.bandsPerPass()[0] + " bands");
        for (int pass = 1; pass < 16; pass++) {
            assertTrue(
                reference.bandsPerPass()[pass] < 32,
                "pass " + pass + " must be a plain rotation, got " + reference.bandsPerPass()[pass] + " bands"
            );
        }

        // and the run must actually have painted something varied, or the comparison is empty
        assertTrue(
            distinctValues(reference.colorsPerPass()[15]) > 8,
            "the window must be painted, got " + distinctValues(reference.colorsPerPass()[15]) + " distinct packed ids"
        );
    }

    @Test
    void sixteenPassesOverAChangingWorldCascadeTheSameBands() {
        final MapBandHarness harness = new MapBandHarness(4, false, true);
        final MapBandHarness.Run reference = harness.run(16, new MapBandHarness.MultisetTally());
        final MapBandHarness.Run candidate = harness.run(16, new MapBandHarness.ShippedTally());

        assertSameRun(reference, candidate, "changing world, scale 4");

        boolean cascaded = false;
        for (final int bands : reference.bandsPerPass()) {
            cascaded |= bands > 32;
        }
        assertTrue(cascaded, "the changing world must cascade at least once, bands per pass " + Arrays.toString(reference.bandsPerPass()));
    }

    @Test
    void aCeilingDimensionTakesTheSingleColourBranchAndStaysIdentical() {
        final MapBandHarness harness = new MapBandHarness(1, true, false);
        final MapBandHarness.Run reference = harness.run(4, new MapBandHarness.MultisetTally());
        final MapBandHarness.Run candidate = harness.run(4, new MapBandHarness.ShippedTally());

        assertSameRun(reference, candidate, "ceiling dimension, scale 1");
    }

    @Test
    void theScaleSixteenPixelMatchesTheMultisetOverOneFullBand() {
        // scale 16 means 256 samples per pixel and only eight pixels per band; one band is enough to
        // cover the widest sample list the real loop can hand the tally
        final MapBandHarness harness = new MapBandHarness(16, false, false);
        final MapBandHarness.Run reference = harness.run(1, new MapBandHarness.MultisetTally());
        final MapBandHarness.Run candidate = harness.run(1, new MapBandHarness.ShippedTally());

        assertSameRun(reference, candidate, "still world, scale 16");
    }

    private static void assertSameRun(final MapBandHarness.Run reference, final MapBandHarness.Run candidate, final String what) {
        assertEquals(
            Arrays.toString(reference.bandsPerPass()),
            Arrays.toString(candidate.bandsPerPass()),
            what + ": the cascade must run the same bands"
        );
        assertEquals(reference.colorsPerPass().length, candidate.colorsPerPass().length, what + ": pass count");
        for (int pass = 0; pass < reference.colorsPerPass().length; pass++) {
            assertSameImage(reference.colorsPerPass()[pass], candidate.colorsPerPass()[pass], what + ", pass " + pass);
        }
    }

    private static void assertSameImage(final byte[] expected, final byte[] actual, final String what) {
        assertEquals(expected.length, actual.length, what + ": image size");
        for (int index = 0; index < expected.length; index++) {
            if (expected[index] != actual[index]) {
                fail(what + ": pixel (" + index % 128 + ", " + index / 128 + ") expected packed id "
                    + expected[index] + ", got " + actual[index]);
            }
        }
    }

    private static int distinctValues(final byte[] colors) {
        final boolean[] seen = new boolean[256];
        int count = 0;
        for (final byte color : colors) {
            if (!seen[color & 0xFF]) {
                seen[color & 0xFF] = true;
                count++;
            }
        }
        return count;
    }
}
