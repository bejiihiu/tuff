package kz.bejiihiu.tuff.bars;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import kz.bejiihiu.tuff.compute.config.ConfigProblem;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code bars} section: one key per value, a broken value falls back with a word, and the shipped
 * template describes exactly the keys the parser knows - the same strictness the rest of {@code tuff.yml}
 * is held to.
 */
class BarsConfigTest {

    @TempDir
    Path directory;

    @Test
    void everyKeyMapsOneToOne() {
        final Parsed parsed = this.parse("""
            bars:
              reconcile-ticks: 30
              ram:
                interval-ticks: 10
                good-percent: 55.0
                medium-percent: 75.0
              tps:
                interval-ticks: 15
                window: 5m
                good: 19.0
                medium: 16.5
              mspt:
                interval-ticks: 25
                badge: tick
                good-millis: 35.0
                medium-millis: 45.0
              players:
                interval-ticks: 60
              world:
                interval-ticks: 50
            """);

        assertTrue(parsed.problems().isEmpty(), () -> "no problem expected: " + parsed.problems());
        final BarsConfig config = parsed.config();

        assertEquals(30, config.reconcileTicks());
        assertEquals(10, config.ram().intervalTicks());
        assertEquals(55.0d, config.ram().thresholds().good());
        assertEquals(75.0d, config.ram().thresholds().medium());
        assertTrue(config.ram().thresholds().lowerIsBetter());
        assertEquals(15, config.tps().intervalTicks());
        assertEquals(TpsWindow.FIVE_MINUTES, config.tps().window());
        assertEquals(19.0d, config.tps().thresholds().good());
        assertFalse(config.tps().thresholds().lowerIsBetter());
        assertEquals(25, config.mspt().intervalTicks());
        assertEquals("tick", config.mspt().badge());
        assertEquals(60, config.players().intervalTicks());
        assertEquals(50, config.world().intervalTicks());
        assertEquals(10, config.intervalTicks(BarId.RAM));
        assertEquals(50, config.intervalTicks(BarId.WORLD));
    }

    @Test
    void theShippedTemplateParsesCleanlyIntoTheDefaults() throws IOException {
        final YamlConfiguration shipped = shippedTemplate();

        final Parsed parsed = this.parse(shipped);

        assertTrue(parsed.problems().isEmpty(), () -> "the shipped bars section must be clean: " + parsed.problems());
        assertEquals(BarsConfig.defaults(), parsed.config(), "the file documents the defaults it ships");
    }

    @Test
    void theSectionAndTheTemplateAgreeOnEveryKey() throws IOException {
        final Set<String> flat = new LinkedHashSet<>(BarsConfig.flatten(BarsConfig.defaults()).keySet());
        final YamlConfiguration template = shippedTemplate();
        final Set<String> shipped = new LinkedHashSet<>();
        for (final String key : template.getKeys(true)) {
            // getKeys(true) still lists the sections themselves; only leaves are comparable
            if (key.startsWith(BarsConfig.SECTION + ".") && !template.isConfigurationSection(key)) {
                shipped.add(key);
            }
        }

        assertEquals(shipped, flat, "a key the template has but the fallback misses (or the other way round)");
    }

    @Test
    void aMissingSectionIsTheDefaults() {
        final Parsed parsed = this.parse("bstats:\n  plugin-id: 0\n");

        assertTrue(parsed.problems().isEmpty());
        assertEquals(BarsConfig.defaults(), parsed.config());
    }

    @Test
    void aCadenceThatIsNotAWholeNumberOfTicksFallsBack() {
        final Parsed parsed = this.parse("""
            bars:
              ram:
                interval-ticks: 0
              players:
                interval-ticks: 2.5
              world:
                interval-ticks: 9999
            """);

        assertEquals(BarsConfig.defaults().ram().intervalTicks(), parsed.config().ram().intervalTicks());
        assertEquals(BarsConfig.defaults().players().intervalTicks(), parsed.config().players().intervalTicks());
        assertEquals(BarsConfig.defaults().world().intervalTicks(), parsed.config().world().intervalTicks());
        assertEquals(3, parsed.problems().size(), () -> "one word per value: " + parsed.problems());
    }

    @Test
    void aSwappedThresholdPairIsPutBackInOrder() {
        final Parsed parsed = this.parse("""
            bars:
              ram:
                good-percent: 90.0
                medium-percent: 40.0
              tps:
                good: 10.0
                medium: 16.0
            """);

        assertEquals(40.0d, parsed.config().ram().thresholds().good());
        assertEquals(90.0d, parsed.config().ram().thresholds().medium());
        assertEquals(16.0d, parsed.config().tps().thresholds().good());
        assertEquals(10.0d, parsed.config().tps().thresholds().medium());
        assertEquals(2, parsed.problems().size(), () -> "a swap is reported, not silent: " + parsed.problems());
        assertTrue(parsed.problems().get(0).detail().contains("swapping"));
    }

    @Test
    void anUnknownWindowFallsBackToOneMinute() {
        final Parsed parsed = this.parse("""
            bars:
              tps:
                window: 2m
            """);

        assertEquals(TpsWindow.ONE_MINUTE, parsed.config().tps().window());
        assertEquals(1, parsed.problems().size());
        assertTrue(parsed.problems().get(0).key().equals("bars.tps.window"));
    }

    @Test
    void anEmptyBadgeFallsBackToTheDefault() {
        final Parsed parsed = this.parse("""
            bars:
              mspt:
                badge: ""
            """);

        assertEquals("ms", parsed.config().mspt().badge());
        assertEquals(1, parsed.problems().size());
    }

    @Test
    void aValueOutsideItsRangeFallsBack() {
        final Parsed parsed = this.parse("""
            bars:
              tps:
                good: 25.0
              mspt:
                medium-millis: -5.0
            """);

        assertEquals(BarsConfig.defaults().tps().thresholds(), parsed.config().tps().thresholds());
        assertEquals(BarsConfig.defaults().mspt().thresholds(), parsed.config().mspt().thresholds());
        assertEquals(2, parsed.problems().size(), () -> parsed.problems().toString());
    }

    @Test
    void quotedNumbersStillParse() {
        final Parsed parsed = this.parse("""
            bars:
              ram:
                good-percent: "65.5"
              players:
                interval-ticks: "10"
            """);

        assertTrue(parsed.problems().isEmpty(), () -> parsed.problems().toString());
        assertEquals(65.5d, parsed.config().ram().thresholds().good());
        assertEquals(10, parsed.config().players().intervalTicks());
    }

    @Test
    void anUnknownKeyIsReportedAndIgnored() {
        final List<ConfigProblem> problems = new ArrayList<>();
        final YamlConfiguration file = yaml("""
            bars:
              turbo: true
              ram:
                interval-ticks: 20
                warp: 3
            """);

        BarsConfig.reportUnknownKeys(file.getConfigurationSection("bars"), problems);

        assertEquals(2, problems.size(), () -> problems.toString());
        assertTrue(problems.get(0).key().equals("bars.turbo"));
        assertTrue(problems.get(1).key().equals("bars.ram.warp"));
    }

    @Test
    void aMissingFileReadsAsTheDefaults() {
        final List<String> warnings = new ArrayList<>();

        final BarsConfig config = BarsConfig.read(this.directory.resolve("absent.yml"), warnings::add);

        assertEquals(BarsConfig.defaults(), config);
        assertTrue(warnings.isEmpty(), () -> "a missing file is not a problem: " + warnings);
    }

    @Test
    void aBrokenFileReadsAsTheDefaultsAndSaysSo() throws IOException {
        final Path file = this.directory.resolve("tuff.yml");
        Files.writeString(file, "bars: [this is not a section", StandardCharsets.UTF_8);
        final List<String> warnings = new ArrayList<>();

        final BarsConfig config = BarsConfig.read(file, warnings::add);

        assertEquals(BarsConfig.defaults(), config);
        assertEquals(1, warnings.size(), () -> warnings.toString());
    }

    @Test
    void theReadOfARealFileReportsItsBadValues() throws IOException {
        final Path file = this.directory.resolve("tuff.yml");
        Files.writeString(file, "bars:\n  ram:\n    interval-ticks: -3\n", StandardCharsets.UTF_8);
        final List<String> warnings = new ArrayList<>();

        final BarsConfig config = BarsConfig.read(file, warnings::add);

        assertEquals(BarsConfig.defaults().ram().intervalTicks(), config.ram().intervalTicks());
        assertEquals(1, warnings.size(), () -> warnings.toString());
        assertTrue(warnings.get(0).startsWith("bars config: bars.ram.interval-ticks"), warnings.get(0));
    }

    private Parsed parse(final String text) {
        return this.parse(yaml(text));
    }

    private Parsed parse(final YamlConfiguration file) {
        final List<ConfigProblem> problems = new ArrayList<>();
        final BarsConfig config = BarsConfig.parse(file, problems);
        return new Parsed(config, List.copyOf(problems));
    }

    private static YamlConfiguration yaml(final String text) {
        final YamlConfiguration configuration = new YamlConfiguration();
        try {
            configuration.loadFromString(text);
        } catch (final InvalidConfigurationException ex) {
            throw new IllegalArgumentException("the test file is not valid yaml", ex);
        }
        return configuration;
    }

    private static YamlConfiguration shippedTemplate() throws IOException {
        final InputStream stream = BarsConfigTest.class.getClassLoader().getResourceAsStream("tuff/tuff.yml");
        assertNotNull(stream, "the shipped template must stay on the classpath");
        try (stream) {
            final YamlConfiguration configuration = new YamlConfiguration();
            try {
                configuration.loadFromString(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            } catch (final InvalidConfigurationException ex) {
                throw new IOException("the shipped template is not valid yaml", ex);
            }
            return configuration;
        }
    }

    /**
     * One parse run: what came out and what had to be said about it.
     *
     * @param config   the parsed section
     * @param problems every value that fell back
     */
    private record Parsed(BarsConfig config, List<ConfigProblem> problems) {
    }
}
