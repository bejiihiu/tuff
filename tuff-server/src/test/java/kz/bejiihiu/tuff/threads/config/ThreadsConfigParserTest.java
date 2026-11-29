package kz.bejiihiu.tuff.threads.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import kz.bejiihiu.tuff.compute.config.ConfigProblem;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class ThreadsConfigParserTest {

    @Test
    void templateParsesCleanlyAndMatchesTheDocumentedDefaults() throws IOException, InvalidConfigurationException {
        final Parsed parsed = parse(template());

        assertTrue(parsed.problems().isEmpty(), () -> "template must parse cleanly, got " + parsed.problems());
        assertEquals(ThreadManagementSettings.defaults(), parsed.settings());
        assertTrue(parsed.settings().enabled());
        assertTrue(parsed.settings().anyManagementEnabled(), "every pool is managed, so the question has one answer");
    }

    @Test
    void everyKeyMapsOneToOne() {
        final Parsed parsed = parse("""
            thread-management:
              enabled: false
              resources:
                cpu-aware: false
                reserve-cores: 3
                max-concurrent-tasks: 12
                load-shedding: true
              lifecycle:
                centralized-thread-factory: false
                monitor-threads: false
              region-execution:
                managed: true
                preserve-folia-scheduling: true
                scheduler: work-stealing
                threads: 6
                grid-exponent: 2
                kairos-unstable: false
              async-compute:
                managed: true
                max-threads: 4
              execution-pools:
                network:
                  managed: true
                  preserve-specialization: true
                chunk-system:
                  managed: true
                  preserve-specialization: true
                compute:
                  managed: true
                  preserve-specialization: true
              metrics:
                enabled: false
                per-pool: false
                per-thread: false
            """);

        assertTrue(parsed.problems().isEmpty(), () -> "unexpected problems: " + parsed.problems());
        final ThreadManagementSettings settings = parsed.settings();
        assertTrue(settings.enabled(), "the retired switch cannot report a manager that is off");
        assertEquals(new ThreadManagementSettings.Resources(false, 3, 12, true), settings.resources());
        assertEquals(new ThreadManagementSettings.Lifecycle(false, false), settings.lifecycle());
        assertEquals(6, settings.regionExecution().threads());
        assertEquals(
            SchedulerMirror.current(),
            settings.regionExecution().scheduler(),
            "the scheduler comes from paper-global.yml, never from a tuff key"
        );
        assertEquals(new ThreadManagementSettings.AsyncCompute(true, 4), settings.asyncCompute());
        assertEquals(
            new ThreadManagementSettings.Pools(
                new ThreadManagementSettings.PoolSettings(true, true),
                new ThreadManagementSettings.PoolSettings(true, true),
                new ThreadManagementSettings.PoolSettings(true, true)
            ),
            settings.executionPools()
        );
        assertEquals(new ThreadManagementSettings.Metrics(false, false, false), settings.metrics());
        assertTrue(settings.anyManagementEnabled());
        assertTrue(settings.computeManaged());
    }

    @Test
    void tickPressureKeysMapOneToOne() {
        final Parsed parsed = parse("""
            thread-management:
              async-compute:
                tick-pressure:
                  enabled: true
                  enter-lag-fraction: 0.5
                  enter-min-tps: 18.5
                  exit-min-tps: 19.8
                  exit-windows: 4
                  cooldown-seconds: 9
                  max-reserve-cores: 3
                  step-cores: 2
            """);

        assertTrue(parsed.problems().isEmpty(), () -> "unexpected problems: " + parsed.problems());
        assertEquals(
            new ThreadManagementSettings.AsyncCompute.TickPressure(true, 0.5d, 18.5d, 19.8d, 4, 9, 3, 2),
            parsed.settings().tickPressure()
        );
    }

    @Test
    void anInvertedHysteresisBandRejectsTheTickPressureSection() {
        final Parsed parsed = parse("""
            thread-management:
              async-compute:
                tick-pressure:
                  enabled: true
                  exit-min-tps: 18.0
            """);

        assertEquals(ThreadManagementSettings.AsyncCompute.TickPressure.defaults(), parsed.settings().tickPressure());
        assertEquals(1, parsed.problems().size(), () -> "expected one problem, got " + parsed.problems());
        assertEquals("thread-management.async-compute.tick-pressure", parsed.problems().getFirst().key());
    }

    @Test
    void anUnknownTickPressureKeyIsReported() {
        final Parsed parsed = parse("""
            thread-management:
              async-compute:
                tick-pressure:
                  enabled: true
                  sparkles: true
            """);

        assertTrue(parsed.settings().tickPressure().enabled());
        assertTrue(parsed.problems().stream().anyMatch(problem ->
            problem.key().equals("thread-management.async-compute.tick-pressure.sparkles")));
    }

    @Test
    void theRetiredComputeKeysCannotChangeTheAnswer() {
        final Parsed poolKey = parse("""
            thread-management:
              execution-pools:
                compute:
                  managed: true
            """);
        assertTrue(poolKey.problems().isEmpty(), () -> "unexpected problems: " + poolKey.problems());

        final Parsed alias = parse("""
            thread-management:
              async-compute:
                managed: true
            """);

        final Parsed neither = parse("""
            thread-management:
              enabled: true
            """);

        for (final Parsed parsed : List.of(poolKey, alias, neither)) {
            assertTrue(parsed.settings().computeManaged(), "the compute pool is always managed");
            assertTrue(parsed.settings().anyManagementEnabled(), "and so is every other pool");
        }
    }

    @Test
    void anUnreadableKeyFallsBackToItsDefaultAndIsReported() throws IOException, InvalidConfigurationException {
        final YamlConfiguration configuration = template();
        configuration.set("thread-management.resources.reserve-cores", "lots");
        configuration.set("thread-management.region-execution.threads", "maybe");

        final List<ConfigProblem> problems = new ArrayList<>();
        final ThreadManagementSettings settings = ThreadsConfigParser.parse(configuration, problems);

        final ThreadManagementSettings defaults = ThreadManagementSettings.defaults();
        assertEquals(defaults.resources().reserveCores(), settings.resources().reserveCores(),
            "an unreadable number must keep its default");
        assertEquals(defaults.regionExecution().threads(), settings.regionExecution().threads(),
            "an unreadable number must keep its default");
        assertEquals(2, problems.size(), () -> "expected two problems, got " + problems);
        assertTrue(problems.stream().anyMatch(problem ->
            problem.key().equals("thread-management.resources.reserve-cores")));
        assertTrue(problems.stream().anyMatch(problem ->
            problem.key().equals("thread-management.region-execution.threads")));
    }

    @Test
    void aContradictorySectionFallsBackToDefaultsInsteadOfHalfSurviving() throws IOException, InvalidConfigurationException {
        final YamlConfiguration configuration = template();
        configuration.set("thread-management.region-execution.threads", 0);

        final List<ConfigProblem> problems = new ArrayList<>();
        final ThreadManagementSettings settings = ThreadsConfigParser.parse(configuration, problems);

        assertEquals(ThreadManagementSettings.RegionExecution.defaults(), settings.regionExecution());
        assertEquals(1, problems.size(), () -> "expected one problem, got " + problems);
        assertEquals("thread-management.region-execution", problems.getFirst().key());
    }

    @Test
    void theRetiredFoliaSchedulingKeyIsIgnoredRatherThanHonoured() throws IOException, InvalidConfigurationException {
        final YamlConfiguration configuration = template();
        configuration.set("thread-management.region-execution.preserve-folia-scheduling", false);

        final List<ConfigProblem> problems = new ArrayList<>();
        final ThreadManagementSettings settings = ThreadsConfigParser.parse(configuration, problems);

        assertTrue(settings.regionExecution().preserveFoliaScheduling(),
            "Folia scheduling is an invariant, so there is no value that could turn it off");
        assertTrue(problems.isEmpty(), () -> "a retired key must not be reported, got " + problems);
    }

    @Test
    void unknownKeysAreReportedWithTheirFullPath() throws IOException, InvalidConfigurationException {
        final YamlConfiguration configuration = template();
        configuration.set("thread-management.mystery", true);
        configuration.set("thread-management.metrics.sparkles", true);

        final List<ConfigProblem> problems = new ArrayList<>();
        ThreadsConfigParser.parse(configuration, problems);

        assertTrue(problems.stream().anyMatch(problem -> problem.key().equals("thread-management.mystery")));
        assertTrue(problems.stream().anyMatch(problem -> problem.key().equals("thread-management.metrics.sparkles")));
    }

    @Test
    void aMissingSectionUsesTheObserveOnlyDefaults() {
        final List<ConfigProblem> problems = new ArrayList<>();
        final ThreadManagementSettings settings = ThreadsConfigParser.parse(new YamlConfiguration(), problems);

        assertEquals(ThreadManagementSettings.defaults(), settings);
        assertEquals(1, problems.size());
        assertEquals(ThreadsConfigParser.SECTION, problems.getFirst().key());
    }

    @Test
    void flattenCoversEveryKeyOfTheSection() throws IOException, InvalidConfigurationException {
        final Map<String, String> flat = ThreadsConfigParser.flatten(parse(template()).settings());

        assertEquals(16, flat.size(), () -> "unexpected key count: " + flat.keySet());
        assertEquals("1", flat.get("thread-management.resources.reserve-cores"));
        assertEquals("-1", flat.get("thread-management.resources.max-concurrent-tasks"));
        assertEquals("-1", flat.get("thread-management.region-execution.threads"));
        assertEquals("false", flat.get("thread-management.region-execution.metrics.jfr"));
        assertEquals("-1", flat.get("thread-management.region-execution.kairos.max-threads"));
        assertEquals("30", flat.get("thread-management.region-execution.kairos.keep-alive-seconds"));
        assertEquals("10", flat.get("thread-management.region-execution.kairos.spawn-rate-per-second"));
        assertEquals("true", flat.get("thread-management.metrics.per-pool"));
        assertEquals("true", flat.get("thread-management.metrics.per-thread"));
        assertEquals("0.25", flat.get("thread-management.async-compute.tick-pressure.enter-lag-fraction"));
        assertEquals("19.5", flat.get("thread-management.async-compute.tick-pressure.exit-min-tps"));
        // the retired switches are not part of the schema, so a diff can never report them again
        for (final String retired : List.of(
            "thread-management.enabled",
            "thread-management.resources.load-shedding",
            "thread-management.region-execution.managed",
            "thread-management.region-execution.scheduler",
            "thread-management.execution-pools.compute.managed",
            "thread-management.async-compute.tick-pressure.enabled"
        )) {
            assertFalse(flat.containsKey(retired), retired + " must not be in the flattened view");
        }
    }

    @Test
    void regionTickRecordingIsArmedSeparatelyFromTheKairosFund() throws IOException, InvalidConfigurationException {
        final Parsed armed = parse("""
            thread-management:
              region-execution:
                metrics:
                  jfr: true
            """);
        assertTrue(armed.problems().isEmpty(), () -> "unexpected problems: " + armed.problems());
        assertTrue(armed.settings().regionExecution().metricsJfr());

        final YamlConfiguration configuration = template();
        configuration.set("thread-management.region-execution.metrics.jfr", "maybe");
        final List<ConfigProblem> problems = new ArrayList<>();
        final ThreadManagementSettings settings = ThreadsConfigParser.parse(configuration, problems);

        assertFalse(settings.regionExecution().metricsJfr(), "a bad value must fall back to off");
        assertEquals(1, problems.size(), () -> "expected one problem, got " + problems);
        assertEquals("thread-management.region-execution.metrics.jfr", problems.getFirst().key());
    }

    @Test
    void kairosFundLimitsMapOneToOne() {
        final Parsed parsed = parse("""
            thread-management:
              region-execution:
                scheduler: kairos
                kairos-unstable: true
                threads: 3
                kairos:
                  elastic: true
                  max-threads: 7
                  keep-alive-seconds: 5
                  spawn-rate-per-second: 2
            """);

        assertTrue(parsed.problems().isEmpty(), () -> "unexpected problems: " + parsed.problems());
        assertEquals(
            new ThreadManagementSettings.RegionExecution.Kairos(true, 7, 5, 2),
            parsed.settings().regionExecution().kairos()
        );
    }

    @Test
    void anImpossibleKairosCeilingRejectsTheSection() {
        final Parsed parsed = parse("""
            thread-management:
              region-execution:
                kairos:
                  max-threads: 0
            """);

        assertEquals(
            ThreadManagementSettings.RegionExecution.Kairos.defaults(),
            parsed.settings().regionExecution().kairos()
        );
        assertEquals(1, parsed.problems().size(), () -> "expected one problem, got " + parsed.problems());
        assertEquals("thread-management.region-execution.kairos", parsed.problems().getFirst().key());
    }

    private static YamlConfiguration template() throws IOException, InvalidConfigurationException {
        try (InputStream stream = ThreadsConfigParserTest.class.getClassLoader().getResourceAsStream("tuff/tuff.yml")) {
            assertNotNull(stream, "the shipped template must be on the test classpath");
            try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                final YamlConfiguration configuration = new YamlConfiguration();
                configuration.load(reader);
                return configuration;
            }
        }
    }

    private static Parsed parse(final String yaml) {
        final YamlConfiguration configuration = new YamlConfiguration();
        try {
            configuration.loadFromString(yaml);
        } catch (final InvalidConfigurationException ex) {
            throw new IllegalArgumentException("the test YAML must be valid", ex);
        }
        return parse(configuration);
    }

    private static Parsed parse(final YamlConfiguration configuration) {
        final List<ConfigProblem> problems = new ArrayList<>();
        final ThreadManagementSettings settings = ThreadsConfigParser.parse(configuration, problems);
        return new Parsed(settings, problems);
    }

    private record Parsed(ThreadManagementSettings settings, List<ConfigProblem> problems) {
    }
}
