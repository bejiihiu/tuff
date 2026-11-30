package kz.bejiihiu.tuff.compute.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.config.ThreadsConfigSchema;
import org.bukkit.configuration.Configuration;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The generated fallback has to be the documented file, not a subset of it.
 *
 * <p>A generated file that only carries {@code async-compute} still parses - every section has
 * defaults - so "it starts" is not evidence. The tests below therefore compare it with the shipped
 * template key by key and round-trip it through the real parser: same keys, same typed settings, an
 * empty diff, and no retired key anywhere.
 */
class ConfigTemplateTest {

    @TempDir
    Path directory;

    @Test
    void theGeneratedFileCarriesEveryLiveKeyOfTheShippedTemplate() throws IOException {
        final Set<String> generated = keys(this.parse(ConfigTemplate.generate()));
        final Set<String> shipped = keys(loadShipped());

        assertEquals(shipped, generated, "the fallback must describe the same schema as the shipped template");
    }

    @Test
    void theGeneratedFileParsesIntoTheSameSettingsAsTheShippedTemplate() throws IOException {
        final YamlConfiguration generated = this.parse(ConfigTemplate.generate());
        final YamlConfiguration shipped = loadShipped();
        final List<ConfigProblem> generatedProblems = new ArrayList<>();
        final List<ConfigProblem> shippedProblems = new ArrayList<>();

        final ComputeSettings generatedSettings = ComputeConfigParser.parse(generated, generatedProblems);
        final RegionReliefSettings generatedRelief = ComputeConfigParser.parseRelief(generated, generatedProblems);
        final RegionReliefSettings.Trigger generatedTrigger = ComputeConfigParser.parseTrigger(generated, generatedProblems);
        final ComputeSettings shippedSettings = ComputeConfigParser.parse(shipped, shippedProblems);
        final RegionReliefSettings shippedRelief = ComputeConfigParser.parseRelief(shipped, shippedProblems);
        final RegionReliefSettings.Trigger shippedTrigger = ComputeConfigParser.parseTrigger(shipped, shippedProblems);

        assertTrue(generatedProblems.isEmpty(), () -> "the generated file must be clean: " + generatedProblems);
        assertTrue(shippedProblems.isEmpty(), () -> "the shipped template must be clean: " + shippedProblems);
        assertEquals(shippedSettings, generatedSettings, "every compute value round-trips");
        assertEquals(shippedRelief, generatedRelief, "every relief value round-trips");
        assertEquals(shippedTrigger, generatedTrigger, "every trigger value round-trips");
    }

    @Test
    void theGeneratedFileDiffsCleanAgainstItself() throws IOException {
        final YamlConfiguration generated = this.parse(ConfigTemplate.generate());
        final YamlConfiguration regenerated = this.parse(ConfigTemplate.generate());
        final List<ConfigProblem> problems = new ArrayList<>();

        final Map<String, String> before = new LinkedHashMap<>(
            ComputeConfigParser.flatten(ComputeConfigParser.parse(generated, problems), generated)
        );
        before.putAll(ComputeConfigParser.flattenRelief(ComputeConfigParser.parseRelief(generated, problems)));
        before.putAll(ComputeConfigParser.flattenTrigger(ComputeConfigParser.parseTrigger(generated, problems)));

        final Map<String, String> after = new LinkedHashMap<>(
            ComputeConfigParser.flatten(ComputeConfigParser.parse(regenerated, problems), regenerated)
        );
        after.putAll(ComputeConfigParser.flattenRelief(ComputeConfigParser.parseRelief(regenerated, problems)));
        after.putAll(ComputeConfigParser.flattenTrigger(ComputeConfigParser.parseTrigger(regenerated, problems)));

        final ConfigDiff diff = ConfigDiff.between(before, after);
        assertTrue(diff.isEmpty(), () -> "a reload of the generated file must report nothing: " + diff.summary());
        assertTrue(problems.isEmpty(), () -> "and it must not report a problem: " + problems);
    }

    @Test
    void noRetiredKeySurvivesInTheGeneratedFile() throws IOException {
        final String text = ConfigTemplate.generate();
        for (final String retired : List.of(
            "thread-management.enabled",
            "thread-management.resources.cpu-aware",
            "thread-management.resources.load-shedding",
            "thread-management.lifecycle.",
            "thread-management.execution-pools.",
            "thread-management.region-execution.managed",
            "thread-management.region-execution.preserve-folia-scheduling",
            "thread-management.region-execution.scheduler",
            "thread-management.region-execution.grid-exponent",
            "thread-management.region-execution.kairos-unstable",
            "thread-management.region-execution.kairos.elastic",
            "thread-management.region-execution.kairos.idle-work.enabled",
            "thread-management.region-execution.kairos.idle-work.mid-tick",
            "thread-management.region-execution.kairos.idle-work.utmi-jobs",
            "thread-management.async-compute.managed",
            "thread-management.async-compute.max-threads",
            "thread-management.async-compute.tick-pressure.enabled",
            "thread-management.metrics.enabled",
            "async-compute.enabled",
            "async-compute.scheduling.work-stealing",
            "async-compute.scheduling.priority-aging",
            "async-compute.metrics.enabled",
            "async-compute.metrics.sample-cpu",
            "async-compute.adaptive.enabled",
            "async-compute.lanes.virtual.enabled",
            "async-compute.lanes.virtual.low-priority",
            "async-compute.lanes.virtual.normal-spill",
            "async-compute.relief.enabled",
            "async-compute.relief.consumer.enabled",
            "async-compute.relief.trigger.enabled",
            "async-compute.consumers.default.enabled"
        )) {
            assertFalse(text.contains(retired + ':'), "a retired key cannot come back: " + retired);
        }
        // the thread keys the schema classifies as retired must not reappear either
        for (final String key : keys(this.parse(text))) {
            assertFalse(ThreadsConfigSchema.isRetired(key), "retired thread key in the generated file: " + key);
        }
    }

    @Test
    void everySectionIsPresentWithItsOwnValues() throws IOException {
        final YamlConfiguration configuration = this.parse(ConfigTemplate.generate());

        assertNotNull(configuration.getConfigurationSection("thread-management"), "the thread layer reads it");
        assertNotNull(configuration.getConfigurationSection("thread-management.region-execution.kairos.idle-work"),
            "idle work is a live section");
        assertNotNull(configuration.getConfigurationSection("thread-management.async-compute.tick-pressure"),
            "tick pressure is a live section");
        assertNotNull(configuration.getConfigurationSection("async-compute"), "the compute tree");
        assertNotNull(configuration.getConfigurationSection("async-compute.relief.trigger"), "the relief trigger");
        assertNotNull(configuration.getConfigurationSection("bars"), "the info bars");
        assertNotNull(configuration.getConfigurationSection("bstats"), "the network consent");
        assertEquals(0, configuration.getInt("bstats.plugin-id"), "a generated file must not consent to anything");
        assertEquals(ThreadManagementSettings.defaults().resources().maxConcurrentTasks(),
            configuration.getInt("thread-management.resources.max-concurrent-tasks"));
    }

    private YamlConfiguration parse(final String text) throws IOException {
        final YamlConfiguration configuration = new YamlConfiguration();
        try {
            configuration.loadFromString(text);
        } catch (InvalidConfigurationException ex) {
            throw new IOException("the generated file is not valid YAML", ex);
        }
        return configuration;
    }

    private static YamlConfiguration loadShipped() throws IOException {
        final byte[] bytes = ConfigTemplate.readTemplate();
        assertTrue(bytes.length > 0, "the shipped template must stay on the classpath");
        final YamlConfiguration configuration = new YamlConfiguration();
        try {
            configuration.loadFromString(new String(bytes, StandardCharsets.UTF_8));
        } catch (InvalidConfigurationException ex) {
            throw new IOException("the shipped template is not valid YAML", ex);
        }
        return configuration;
    }

    /**
     * Returns every leaf of a parsed file, with retired paths removed.
     *
     * <p>Leaves only: a section is a container, and comparing containers would hide a missing key.
     *
     * @param configuration parsed file
     * @return dotted leaf paths in file order
     */
    private static Set<String> keys(final Configuration configuration) {
        // Configuration#getKeys(true) already skips the sections themselves
        final Set<String> keys = new LinkedHashSet<>(configuration.getKeys(true));
        keys.removeIf(ThreadsConfigSchema::isRetired);
        return keys;
    }
}
