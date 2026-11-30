package kz.bejiihiu.tuff.bars;

import java.util.Map;
import kz.bejiihiu.tuff.commands.TuffStyle;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pure half of the presentation: which band a threshold picks, which colour that band becomes, and
 * what the line says.
 */
class BarStyleTest {

    @Test
    void thresholdsPickTheBandForBothDirections() {
        final HealthThresholds heap = new HealthThresholds(60.0d, 80.0d, true);
        assertEquals(BarHealth.GOOD, heap.health(50.0d));
        assertEquals(BarHealth.MEDIUM, heap.health(70.0d));
        assertEquals(BarHealth.LOW, heap.health(90.0d));
        assertEquals(BarHealth.UNKNOWN, heap.health(Double.NaN));

        final HealthThresholds tps = new HealthThresholds(18.0d, 15.0d, false);
        assertEquals(BarHealth.GOOD, tps.health(19.5d));
        assertEquals(BarHealth.MEDIUM, tps.health(16.0d));
        assertEquals(BarHealth.LOW, tps.health(10.0d));
        assertEquals(BarHealth.UNKNOWN, tps.health(Double.POSITIVE_INFINITY));
    }

    @Test
    void theBandBecomesTheBossBarColour() {
        assertEquals(BossBar.Color.GREEN, BarStyle.bossBarColour(BarHealth.GOOD));
        assertEquals(BossBar.Color.YELLOW, BarStyle.bossBarColour(BarHealth.MEDIUM));
        assertEquals(BossBar.Color.RED, BarStyle.bossBarColour(BarHealth.LOW));
        assertEquals(BossBar.Color.WHITE, BarStyle.bossBarColour(BarHealth.UNKNOWN));
    }

    @Test
    void theMarkCarriesHealthOnTheActionbarAndTheBrandOnTheBossbar() {
        final BarReading reading = new BarReading(0.5d, BarHealth.LOW, Map.of(
            "used", "2.0", "max", "4.0", "pct", "50"
        ));

        assertEquals(BarStyle.BRAND, BarStyle.line(BarId.RAM, reading, BarSurface.BOSSBAR).color());
        assertEquals(BarStyle.DANGER, BarStyle.line(BarId.RAM, reading, BarSurface.ACTIONBAR).color());
    }

    @Test
    void progressIsClampedAndMissingReadingsRenderEmpty() {
        assertEquals(0.5f, BarStyle.progress(new BarReading(0.5d, BarHealth.GOOD, Map.of())));
        assertEquals(1.0f, BarStyle.progress(new BarReading(4.0d, BarHealth.GOOD, Map.of())));
        assertEquals(0.0f, BarStyle.progress(new BarReading(-2.0d, BarHealth.GOOD, Map.of())));
        assertEquals(0.0f, BarStyle.progress(new BarReading(Double.NaN, BarHealth.UNKNOWN, Map.of())));
    }

    @Test
    void theRamLineCarriesTheNumbersAndTheUnit() {
        final String line = text(BarStyle.line(BarId.RAM, new BarReading(0.5d, BarHealth.GOOD, Map.of(
            "used", "2.0", "max", "4.0", "pct", "50"
        )), BarSurface.BOSSBAR));

        assertTrue(line.startsWith("◆ "), line);
        assertTrue(line.contains("RAM"), line);
        assertTrue(line.contains("2.0/4.0"), line);
        assertTrue(line.contains("GiB"), line);
        assertTrue(line.contains("50%"), line);
        assertFalse(line.contains("{"), "no template placeholder may survive: " + line);
    }

    @Test
    void theTpsLineNamesTheRegionAndTheWindow() {
        final String line = text(BarStyle.line(BarId.TPS, new BarReading(0.995d, BarHealth.GOOD, Map.of(
            "tps", "19.9", "region", "6,-1", "window", "1m"
        )), BarSurface.BOSSBAR));

        assertTrue(line.contains("TPS"), line);
        assertTrue(line.contains("19.9"), line);
        assertTrue(line.contains("region 6,-1"), line);
        assertTrue(line.contains("1m"), line);
    }

    @Test
    void theMsptLineCarriesTheConfiguredUnit() {
        final String line = text(BarStyle.line(BarId.MSPT, new BarReading(0.25d, BarHealth.GOOD, Map.of(
            "mspt", "12.5", "badge", "ms"
        )), BarSurface.BOSSBAR));

        assertTrue(line.contains("MSPT"), line);
        assertTrue(line.contains("12.5 ms"), line);
    }

    @Test
    void thePlayersLineIsTheOccupancy() {
        final String line = text(BarStyle.line(BarId.PLAYERS, new BarReading(0.12d, BarHealth.UNKNOWN, Map.of(
            "online", "12", "max", "100", "pct", "12"
        )), BarSurface.ACTIONBAR));

        assertTrue(line.contains("Online"), line);
        assertTrue(line.contains("12/100"), line);
    }

    @Test
    void theWorldLineCarriesTheClockTheCoordinatesAndTheWeather() {
        final String line = text(BarStyle.line(BarId.WORLD, new BarReading(0.25d, BarHealth.UNKNOWN, Map.of(
            "world", "world", "time", "12:00", "cycle", "25", "weather", "rain", "coords", "1, 64, -8"
        )), BarSurface.ACTIONBAR));

        assertTrue(line.contains("world"), line);
        assertTrue(line.contains("12:00"), line);
        assertTrue(line.contains("1, 64, -8"), line);
        assertTrue(line.contains("rain"), line);
    }

    @Test
    void anUnknownReadingStillRendersAReadableLine() {
        final String line = text(BarStyle.line(BarId.RAM, BarReading.unknown(Map.of(
            "used", BarFormats.UNKNOWN,
            "max", BarFormats.UNKNOWN,
            "pct", BarFormats.UNKNOWN
        )), BarSurface.ACTIONBAR));

        assertTrue(line.contains("RAM"), line);
        assertTrue(line.contains(BarFormats.UNKNOWN), line);
    }

    @Test
    void aMissingValueRendersAsADash() {
        final String line = text(BarStyle.line(BarId.TPS, new BarReading(0.0d, BarHealth.UNKNOWN, Map.of()),
            BarSurface.BOSSBAR));

        assertEquals(3L, line.chars().filter(c -> c == '—').count(), "tps, region and window each fall back: " + line);
    }

    @Test
    void theColoursAreNamedSoAStylePassTouchesOneFile() {
        assertEquals(TuffStyle.HEADER, BarStyle.BRAND);
        assertEquals(TuffStyle.SECONDARY, BarStyle.MUTED);
        assertEquals(TuffStyle.INFORMATION, BarStyle.VALUE);
        assertEquals(TuffStyle.OK, BarStyle.OK);
        assertEquals(TuffStyle.WARN, BarStyle.WARN);
        assertEquals(TuffStyle.BAD, BarStyle.DANGER);
    }

    @Test
    void theHealthBandsUseTheSharedStatusColours() {
        assertEquals(TuffStyle.OK, BarStyle.healthColour(BarHealth.GOOD));
        assertEquals(TuffStyle.WARN, BarStyle.healthColour(BarHealth.MEDIUM));
        assertEquals(TuffStyle.BAD, BarStyle.healthColour(BarHealth.LOW));
        assertEquals(TuffStyle.SECONDARY, BarStyle.healthColour(BarHealth.UNKNOWN));
    }

    private static String text(final Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }
}
