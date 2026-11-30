package kz.bejiihiu.tuff.bars;

import java.util.Map;
import net.kyori.adventure.bossbar.BossBar;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pure halves of the five metrics. The live server calls are thin wrappers around these; what is
 * pinned here is the formatting, the band each number lands in, and what a missing answer looks like.
 */
class BarMetricsTest {

    private static final HealthThresholds HEAP = new HealthThresholds(60.0d, 80.0d, true);
    private static final HealthThresholds TPS = new HealthThresholds(18.0d, 15.0d, false);
    private static final HealthThresholds MSPT = new HealthThresholds(40.0d, 50.0d, true);

    @Test
    void theHeapReadingIsTheFillAndThePercent() {
        final RamMetric metric = new RamMetric(HEAP, () -> new RamSampler.Snapshot(2L << 30, 4L << 30));

        final BarReading reading = metric.readingOf(new RamSampler.Snapshot(2L << 30, 4L << 30));

        assertEquals(0.5d, reading.fraction(), 0.0001d);
        assertEquals(BarHealth.GOOD, reading.health());
        assertEquals("2.0", reading.values().get("used"));
        assertEquals("4.0", reading.values().get("max"));
        assertEquals("50", reading.values().get("pct"));
        assertEquals(BarId.RAM, metric.bar());
    }

    @Test
    void aMissingHeapSampleIsDashesAndNotACrash() {
        final BarReading reading = new RamMetric(HEAP, () -> null).readingOf(null);

        assertEquals(BarHealth.UNKNOWN, reading.health());
        assertEquals(0.0d, reading.fraction(), 0.0d);
        assertEquals(BarFormats.UNKNOWN, reading.values().get("pct"));
    }

    @Test
    void aRegionThatDoesNotExistIsADash() {
        final TpsMetric metric = new TpsMetric(TPS, TpsWindow.ONE_MINUTE);

        final BarReading reading = metric.readingOf(null, 6, -1);

        assertEquals(BarHealth.UNKNOWN, reading.health());
        assertEquals(BarFormats.UNKNOWN, reading.values().get("tps"));
        assertEquals(BarFormats.UNKNOWN, reading.values().get("region"));
        assertEquals("1m", reading.values().get("window"));
        assertFalse(reading.values().get("tps").contains("{"), "a dash, not a template");
    }

    @Test
    void aRegionArrayThatIsTooShortIsADashAndNotAnIndexOutOfBounds() {
        final TpsMetric metric = new TpsMetric(TPS, TpsWindow.FIFTEEN_MINUTES);

        final BarReading reading = metric.readingOf(new double[] {20.0d}, 0, 0);

        assertEquals(BarHealth.UNKNOWN, reading.health());
    }

    @Test
    void theTpsReadingFillsTheBarAndNamesTheChunk() {
        final TpsMetric metric = new TpsMetric(TPS, TpsWindow.FIFTEEN_SECONDS);

        final BarReading reading = metric.readingOf(new double[] {20.0d, 19.9d, 18.0d, 17.0d, 16.0d}, 6, -1);

        assertEquals(0.995d, reading.fraction(), 0.0001d);
        assertEquals(BarHealth.GOOD, reading.health());
        assertEquals("19.9", reading.values().get("tps"));
        assertEquals("6,-1", reading.values().get("region"));
        assertEquals("15s", reading.values().get("window"));
    }

    @Test
    void aZeroTpsIsNoReadingRatherThanAnEmptyBar() {
        final TpsMetric metric = new TpsMetric(TPS, TpsWindow.ONE_MINUTE);

        final BarReading reading = metric.readingOf(new double[] {0.0d, 0.0d, 0.0d, 0.0d, 0.0d}, 0, 0);

        assertEquals(BarHealth.UNKNOWN, reading.health());
    }

    @Test
    void aMeasuredTickTimeIsTheNumberAndIsNotTildeMarked() {
        final MsptMetric metric = new MsptMetric(MSPT, TpsWindow.ONE_MINUTE, "ms");

        final BarReading reading = metric.measuredReading(12.5d);

        assertEquals(0.25d, reading.fraction(), 0.0001d);
        assertEquals(BarHealth.GOOD, reading.health());
        assertEquals("12.5", reading.values().get("mspt"));
        assertEquals("ms", reading.values().get("badge"));
    }

    @Test
    void theDerivedFallbackIsMarkedAsDerived() {
        final MsptMetric metric = new MsptMetric(MSPT, TpsWindow.ONE_MINUTE, "ms");

        final BarReading reading = metric.derivedReading(10.0d);

        assertEquals("~100.0", reading.values().get("mspt"), "a derived number says so");
        assertEquals(BarHealth.LOW, reading.health(), "ten tps is a hundred millisecond tick");
        assertEquals(1.0d, reading.fraction(), 0.0d, "the fill is clamped at the budget");

        final BarReading healthy = metric.derivedReading(19.9d);
        assertEquals("~50.3", healthy.values().get("mspt"), "a healthy region stays near the budget");
    }

    @Test
    void aDerivedReadingWithoutATpsIsADash() {
        final MsptMetric metric = new MsptMetric(MSPT, TpsWindow.ONE_MINUTE, "ms");

        assertEquals(BarHealth.UNKNOWN, metric.derivedReading(null).health());
        assertEquals(BarFormats.UNKNOWN, metric.derivedReading(0.0d).values().get("mspt"));
    }

    @Test
    void thePlayersReadingIsTheOccupancy() {
        final BarReading reading = new PlayersMetric().readingOf(12, 100);

        assertEquals(0.12d, reading.fraction(), 0.0001d);
        assertEquals("12", reading.values().get("online"));
        assertEquals("100", reading.values().get("max"));
        assertEquals("12", reading.values().get("pct"));
        assertEquals(BarHealth.UNKNOWN, reading.health(), "a full server is not bad and an empty one is not good");
    }

    @Test
    void morePlayersThanSlotsKeepsTheFillInsideTheBar() {
        final BarReading reading = new PlayersMetric().readingOf(120, 100);

        assertEquals(1.0d, reading.fraction(), 0.0d);
        assertEquals("120", reading.values().get("online"), "the real number is shown");
    }

    @Test
    void noSlotsMeansNoPercentage() {
        final BarReading reading = new PlayersMetric().readingOf(3, 0);

        assertEquals(0.0d, reading.fraction(), 0.0d);
        assertEquals(BarFormats.UNKNOWN, reading.values().get("pct"));
    }

    @Test
    void theWorldReadingCarriesTheClockTheWeatherAndTheCoordinates() {
        final WorldMetric metric = new WorldMetric();

        final BarReading morning = metric.readingOf("world", 0L, false, false, 1, 64, -8);
        assertEquals("06:00", morning.values().get("time"), "tick zero is six in the morning");
        assertEquals("clear", morning.values().get("weather"));
        assertEquals("1, 64, -8", morning.values().get("coords"));

        final BarReading noon = metric.readingOf("world", 6_000L, false, false, 0, 0, 0);
        assertEquals("12:00", noon.values().get("time"));
        assertEquals(0.25d, noon.fraction(), 0.0001d);

        assertEquals("rain", metric.readingOf("world", 6_000L, true, false, 0, 0, 0)
            .values().get("weather"));
        assertEquals("thunder", metric.readingOf("world", 6_000L, true, true, 0, 0, 0)
            .values().get("weather"));
    }

    @Test
    void aNegativeWorldTimeWrapsInsteadOfPrintingNonsense() {
        final BarReading reading = new WorldMetric().readingOf("world", -1L, false, false, 0, 0, 0);

        assertEquals("05:59", reading.values().get("time"));
        assertTrue(reading.fraction() >= 0.0d && reading.fraction() < 1.0d);
    }

    @Test
    void aFakeMetricFeedsTheStyleLikeARealOne() {
        final BarMetric fake = new BarMetric() {
            @Override
            public BarId bar() {
                return BarId.TPS;
            }

            @Override
            public BarReading read(final Player player) {
                return new BarReading(1.0d, BarHealth.GOOD, Map.of("tps", "20.0", "region", "0,0", "window", "5s"));
            }
        };

        assertEquals(BarId.TPS, fake.bar());
        final BarReading reading = fake.read(null);
        assertEquals("20.0", reading.values().get("tps"));
        assertEquals(BossBar.Color.GREEN, BarStyle.bossBarColour(reading.health()));
    }

    @Test
    void theThresholdsRefuseAnUnorderedPair() {
        assertThrows(IllegalArgumentException.class, () -> new HealthThresholds(90.0d, 60.0d, true));

        assertThrows(IllegalArgumentException.class, () -> new HealthThresholds(10.0d, 18.0d, false));
    }
}
