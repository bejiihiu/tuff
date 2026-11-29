package kz.bejiihiu.tuff.threads.config;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import kz.bejiihiu.tuff.compute.config.ConfigProblem;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.kairos.KairosGate;
import kz.bejiihiu.tuff.threads.kairos.KairosIdleWork;
import kz.bejiihiu.tuff.threads.kairos.KairosKernel;
import org.bukkit.configuration.Configuration;
import org.bukkit.configuration.ConfigurationSection;
import org.jspecify.annotations.Nullable;

/**
 * Translates the {@code thread-management} section of {@code config/tuff.yml} into
 * {@link ThreadManagementSettings}.
 *
 * <p>The reader never touches the file: it is handed a loaded {@link Configuration} and returns a
 * settings tree. A key that cannot be read keeps its default and is reported; a section whose values
 * contradict each other is validated by its own record, and the whole section falls back to defaults
 * with one problem instead of half a section silently surviving. That is the same trade the compute
 * configuration makes, for the same reason: a server that refuses to boot over one typo is worse than a
 * server that says which typo it ignored.
 *
 * <p>Every feature is always on, so there are no switches left to read. What the section describes is
 * limits; the only booleans that survive are diagnostics ({@code region-execution.metrics.jfr},
 * {@code kairos.metrics.jfr}) and metric detail ({@code metrics.per-pool}, {@code metrics.per-thread}).
 *
 * <p>Keys that used to be switches are retired, not unknown: a file that still carries
 * {@code enabled: false} or {@code region-execution.managed: false} loads without a single warning and
 * the value simply has no effect, because it is no longer part of the schema. The retired list lives in
 * {@link ThreadsConfigSchema}.
 *
 * <p>Enums are written in kebab case ({@code work-stealing} for {@code WORK_STEALING}), counts use
 * {@code -1} for "let the owner decide".
 */
final class ThreadsConfigParser {

    static final String SECTION = "thread-management";

    private static final String RESOURCES_PATH = SECTION + ".resources";
    private static final String REGION_PATH = SECTION + ".region-execution";
    private static final String ASYNC_COMPUTE_PATH = SECTION + ".async-compute";
    private static final String TICK_PRESSURE_PATH = ASYNC_COMPUTE_PATH + ".tick-pressure";
    private static final String METRICS_PATH = SECTION + ".metrics";

    private static final Set<String> SETTINGS_KEYS = Set.of(
        "resources", "region-execution", "async-compute", "metrics"
    );
    private static final Set<String> RESOURCE_KEYS = Set.of("reserve-cores", "max-concurrent-tasks");
    private static final Set<String> REGION_KEYS = Set.of("threads", "kairos", "metrics");
    private static final String REGION_METRICS_PATH = REGION_PATH + ".metrics";
    private static final Set<String> REGION_METRICS_KEYS = Set.of("jfr");
    private static final String KAIROS_PATH = REGION_PATH + ".kairos";
    private static final Set<String> KAIROS_KEYS = Set.of(
        "max-threads", "keep-alive-seconds", "spawn-rate-per-second",
        "catch-up", "steal", "affinity", "lease", "metrics", "idle-work"
    );
    private static final String CATCH_UP_PATH = KAIROS_PATH + ".catch-up";
    private static final Set<String> CATCH_UP_KEYS = Set.of("cap-ticks", "budget-millis");
    private static final String STEAL_PATH = KAIROS_PATH + ".steal";
    private static final Set<String> STEAL_KEYS = Set.of("threshold-millis");
    private static final String AFFINITY_PATH = KAIROS_PATH + ".affinity";
    private static final Set<String> AFFINITY_KEYS = Set.of("local-queue-size");
    private static final String LEASE_PATH = KAIROS_PATH + ".lease";
    private static final Set<String> LEASE_KEYS = Set.of("timeout-seconds");
    private static final String KAIROS_METRICS_PATH = KAIROS_PATH + ".metrics";
    private static final Set<String> KAIROS_METRICS_KEYS = Set.of("jfr");
    private static final String IDLE_PATH = KAIROS_PATH + ".idle-work";
    private static final Set<String> IDLE_KEYS = Set.of(
        "slice-millis", "max-added-lag-millis", "max-share-percent"
    );
    private static final Set<String> ASYNC_COMPUTE_KEYS = Set.of("tick-pressure");
    private static final Set<String> TICK_PRESSURE_KEYS = Set.of(
        "enter-lag-fraction",
        "enter-min-tps",
        "exit-min-tps",
        "exit-windows",
        "cooldown-seconds",
        "max-reserve-cores",
        "step-cores"
    );
    private static final Set<String> METRICS_KEYS = Set.of("per-pool", "per-thread");

    private ThreadsConfigParser() {
    }

    /**
     * Parses the section out of a loaded configuration tree.
     *
     * @param configuration loaded YAML
     * @param problems      problem sink, appended to in place
     * @return the settings, never {@code null}
     */
    static ThreadManagementSettings parse(final Configuration configuration, final List<ConfigProblem> problems) {
        final ThreadManagementSettings defaults = ThreadManagementSettings.defaults();
        // a read that has no kairos block still has an answer for the scheduler: the shipped knobs
        KairosGate.kernel(KairosKernel.defaults());
        KairosGate.idleWork(KairosIdleWork.defaults());
        final ConfigurationSection root = configuration.getConfigurationSection(SECTION);
        if (root == null) {
            problems.add(new ConfigProblem(SECTION, "section is missing, using the defaults"));
            return defaults;
        }
        reportUnknownKeys(root, problems);

        final ThreadManagementSettings.Resources resources = parseResources(
            readSection(root, "resources", RESOURCES_PATH, problems), defaults.resources(), problems
        );
        final ThreadManagementSettings.RegionExecution region = parseRegion(
            readSection(root, "region-execution", REGION_PATH, problems), defaults.regionExecution(), problems
        );
        final ThreadManagementSettings.AsyncCompute asyncCompute = parseAsyncCompute(
            readSection(root, "async-compute", ASYNC_COMPUTE_PATH, problems), defaults.asyncCompute(), problems
        );
        final ThreadManagementSettings.Metrics metrics = parseMetrics(
            readSection(root, "metrics", METRICS_PATH, problems), defaults.metrics(), problems
        );
        return new ThreadManagementSettings(
            resources,
            ThreadManagementSettings.Lifecycle.defaults(),
            region,
            asyncCompute,
            ThreadManagementSettings.Pools.defaults(),
            metrics
        );
    }

    /**
     * Renders settings as dotted keys of {@code config/tuff.yml}.
     *
     * <p>Used by tests and by anything that wants to compare two snapshots; the section has no live
     * reload, so the runtime itself does not flatten it. Only keys that still exist are rendered: a
     * retired key must not show up in a diff, because it is not part of the schema.
     *
     * @param settings settings to render
     * @return ordered map of dotted key to display value
     */
    static Map<String, String> flatten(final ThreadManagementSettings settings) {
        final Map<String, String> flat = new LinkedHashMap<>();

        final ThreadManagementSettings.Resources resources = settings.resources();
        flat.put(RESOURCES_PATH + ".reserve-cores", Integer.toString(resources.reserveCores()));
        flat.put(RESOURCES_PATH + ".max-concurrent-tasks", Integer.toString(resources.maxConcurrentTasks()));

        final ThreadManagementSettings.RegionExecution region = settings.regionExecution();
        flat.put(REGION_PATH + ".threads", Integer.toString(region.threads()));
        flat.put(REGION_METRICS_PATH + ".jfr", Boolean.toString(region.metricsJfr()));
        final ThreadManagementSettings.RegionExecution.Kairos kairos = region.kairos();
        flat.put(KAIROS_PATH + ".max-threads", Integer.toString(kairos.maxThreads()));
        flat.put(KAIROS_PATH + ".keep-alive-seconds", Integer.toString(kairos.keepAliveSeconds()));
        flat.put(KAIROS_PATH + ".spawn-rate-per-second", Integer.toString(kairos.spawnRatePerSecond()));

        final ThreadManagementSettings.AsyncCompute.TickPressure pressure = settings.tickPressure();
        flat.put(TICK_PRESSURE_PATH + ".enter-lag-fraction", Double.toString(pressure.enterLagFraction()));
        flat.put(TICK_PRESSURE_PATH + ".enter-min-tps", Double.toString(pressure.enterMinTps()));
        flat.put(TICK_PRESSURE_PATH + ".exit-min-tps", Double.toString(pressure.exitMinTps()));
        flat.put(TICK_PRESSURE_PATH + ".exit-windows", Integer.toString(pressure.exitWindows()));
        flat.put(TICK_PRESSURE_PATH + ".cooldown-seconds", Integer.toString(pressure.cooldownSeconds()));
        flat.put(TICK_PRESSURE_PATH + ".max-reserve-cores", Integer.toString(pressure.maxReserveCores()));
        flat.put(TICK_PRESSURE_PATH + ".step-cores", Integer.toString(pressure.stepCores()));

        final ThreadManagementSettings.Metrics metrics = settings.metrics();
        flat.put(METRICS_PATH + ".per-pool", Boolean.toString(metrics.perPool()));
        flat.put(METRICS_PATH + ".per-thread", Boolean.toString(metrics.perThread()));
        return flat;
    }

    private static ThreadManagementSettings.Resources parseResources(
        final @Nullable ConfigurationSection section,
        final ThreadManagementSettings.Resources fallback,
        final List<ConfigProblem> problems
    ) {
        if (section == null) {
            return fallback;
        }
        final int reserve = readInt(section, "reserve-cores", fallback.reserveCores(), RESOURCES_PATH + ".reserve-cores", problems);
        final int maxTasks = readInt(
            section, "max-concurrent-tasks", fallback.maxConcurrentTasks(), RESOURCES_PATH + ".max-concurrent-tasks", problems
        );
        try {
            return new ThreadManagementSettings.Resources(reserve, maxTasks);
        } catch (final IllegalArgumentException ex) {
            problems.add(new ConfigProblem(RESOURCES_PATH, "rejected (" + ex.getMessage() + "), using defaults"));
            return fallback;
        }
    }

    private static ThreadManagementSettings.RegionExecution parseRegion(
        final @Nullable ConfigurationSection section,
        final ThreadManagementSettings.RegionExecution fallback,
        final List<ConfigProblem> problems
    ) {
        if (section == null) {
            return fallback;
        }
        final int threads = readInt(section, "threads", fallback.threads(), REGION_PATH + ".threads", problems);
        final boolean metricsJfr = parseRegionMetrics(
            readSection(section, "metrics", REGION_METRICS_PATH, problems), problems
        );
        final ThreadManagementSettings.RegionExecution.Kairos kairosLimits = parseKairos(
            readSection(section, "kairos", KAIROS_PATH, problems), fallback.kairos(), problems
        );
        try {
            // the scheduler is not a tuff key any more: paper-global.yml selects it, and the mirror
            // reports what that file chose instead of letting two files disagree
            return new ThreadManagementSettings.RegionExecution(
                SchedulerMirror.current(), threads, kairosLimits, metricsJfr
            );
        } catch (final IllegalArgumentException | NullPointerException ex) {
            problems.add(new ConfigProblem(REGION_PATH, "rejected (" + ex.getMessage() + "), using defaults"));
            return fallback;
        }
    }

    /**
     * Reads the region tick recording switch.
     *
     * <p>The block is optional and off when absent. An unreadable value is reported and off is kept,
     * because recording is diagnostics: a typo must never turn a diagnostic on, and it must never stop
     * the server.
     *
     * @param section  the {@code region-execution.metrics} section, or {@code null}
     * @param problems problem sink, appended to in place
     * @return whether per-tick recording is armed
     */
    private static boolean parseRegionMetrics(
        final @Nullable ConfigurationSection section,
        final List<ConfigProblem> problems
    ) {
        if (section == null) {
            return false;
        }
        return readBoolean(section, "jfr", false, REGION_METRICS_PATH + ".jfr", problems);
    }

    private static ThreadManagementSettings.RegionExecution.Kairos parseKairos(
        final @Nullable ConfigurationSection section,
        final ThreadManagementSettings.RegionExecution.Kairos fallback,
        final List<ConfigProblem> problems
    ) {
        if (section == null) {
            KairosGate.kernel(KairosKernel.defaults());
            KairosGate.idleWork(KairosIdleWork.defaults());
            return fallback;
        }
        final int maxThreads = readInt(
            section, "max-threads", fallback.maxThreads(), KAIROS_PATH + ".max-threads", problems
        );
        final int keepAlive = readInt(
            section, "keep-alive-seconds", fallback.keepAliveSeconds(), KAIROS_PATH + ".keep-alive-seconds", problems
        );
        final int spawnRate = readInt(
            section, "spawn-rate-per-second", fallback.spawnRatePerSecond(),
            KAIROS_PATH + ".spawn-rate-per-second", problems
        );
        // the tick level knobs are published to the scheduler's gate instead of travelling through the
        // settings record: that record belongs to the thread layer and is shared with pools that have
        // no idea what a tick is. the gate is already the value that crosses this window, so the knobs
        // arrive at the scheduler start with the rest of the kairos block
        final KairosKernel kernel = parseKernel(section, problems);
        final KairosIdleWork idle = parseIdleWork(section, problems);
        final ThreadManagementSettings.RegionExecution.Kairos limits;
        try {
            limits = new ThreadManagementSettings.RegionExecution.Kairos(maxThreads, keepAlive, spawnRate);
        } catch (final IllegalArgumentException ex) {
            problems.add(new ConfigProblem(KAIROS_PATH, "rejected (" + ex.getMessage() + "), using defaults"));
            return fallback;
        }
        // published only once the whole section is accepted: a rejected fund limit must not leave the
        // scheduler running the new tick knobs against the old ones
        KairosGate.kernel(kernel);
        KairosGate.idleWork(idle);
        return limits;
    }

    /**
     * Reads the knobs that act on a single tick or permit and publishes them to the scheduler.
     *
     * <p>A value outside its range is reported and replaced by the documented default rather than by
     * the neighbouring field, so one bad number cannot quietly change two behaviours at once.
     *
     * @param kairos   the {@code kairos} section
     * @param problems problem sink, appended to in place
     * @return the knobs to publish, never {@code null}
     */
    private static KairosKernel parseKernel(final ConfigurationSection kairos, final List<ConfigProblem> problems) {
        final KairosKernel defaults = KairosKernel.defaults();
        final ConfigurationSection catchUp = readSection(kairos, "catch-up", CATCH_UP_PATH, problems);
        final ConfigurationSection steal = readSection(kairos, "steal", STEAL_PATH, problems);
        final ConfigurationSection affinity = readSection(kairos, "affinity", AFFINITY_PATH, problems);
        final ConfigurationSection lease = readSection(kairos, "lease", LEASE_PATH, problems);
        final ConfigurationSection metrics = readSection(kairos, "metrics", KAIROS_METRICS_PATH, problems);
        final int cap = readIntIn(
            catchUp, "cap-ticks", defaults.catchUpCapTicks(), 1, 64,
            CATCH_UP_PATH + ".cap-ticks", problems
        );
        final int budget = readIntIn(
            catchUp, "budget-millis", defaults.catchUpBudgetMillis(), 0, 600_000,
            CATCH_UP_PATH + ".budget-millis", problems
        );
        final int stealThreshold = readIntIn(
            steal, "threshold-millis", defaults.stealThresholdMillis(), 0, 1_000,
            STEAL_PATH + ".threshold-millis", problems
        );
        final int queueSize = readIntIn(
            affinity, "local-queue-size", defaults.affinityQueueSize(), 0, 256,
            AFFINITY_PATH + ".local-queue-size", problems
        );
        final int leaseSeconds = readIntIn(
            lease, "timeout-seconds", defaults.leaseTimeoutMillis() / 1000, 0, 3_600,
            LEASE_PATH + ".timeout-seconds", problems
        );
        final boolean jfr = metrics != null && readBoolean(
            metrics, "jfr", defaults.jfr(), KAIROS_METRICS_PATH + ".jfr", problems
        );
        // long arithmetic on purpose: the width of the conversion is what used to turn a large but
        // valid-looking seconds value into a negative millisecond one, and the kernel then rejected the
        // whole block, resetting every other key with it
        final long leaseMillis = Math.min(Integer.MAX_VALUE, (long) leaseSeconds * 1000L);
        try {
            return new KairosKernel(cap, budget, queueSize, stealThreshold, (int) leaseMillis, jfr);
        } catch (final IllegalArgumentException ex) {
            problems.add(new ConfigProblem(CATCH_UP_PATH, "rejected (" + ex.getMessage() + "), using defaults"));
            return defaults;
        }
    }

    /**
     * Reads the idle path knobs and publishes them to the scheduler.
     *
     * <p>The block is optional. A value outside its range is reported and the whole idle path falls
     * back to the shipped limits, not to a neighbour's value: a slice of zero milliseconds would mean
     * "run without a bound", which is the one thing this feature must never do by accident.
     *
     * @param kairos   the {@code kairos} section, never {@code null}
     * @param problems problem sink, appended to in place
     * @return the knobs to publish, never {@code null}
     */
    private static KairosIdleWork parseIdleWork(
        final ConfigurationSection kairos,
        final List<ConfigProblem> problems
    ) {
        final KairosIdleWork defaults = KairosIdleWork.defaults();
        final ConfigurationSection section = readSection(kairos, "idle-work", IDLE_PATH, problems);
        if (section == null) {
            return defaults;
        }
        final int slice = readInt(
            section, "slice-millis", defaults.sliceMillis(), IDLE_PATH + ".slice-millis", problems
        );
        final int lag = readInt(
            section, "max-added-lag-millis", defaults.maxAddedLagMillis(),
            IDLE_PATH + ".max-added-lag-millis", problems
        );
        final int share = readInt(
            section, "max-share-percent", defaults.maxSharePercent(), IDLE_PATH + ".max-share-percent", problems
        );
        try {
            return new KairosIdleWork(slice, lag, share);
        } catch (final IllegalArgumentException ex) {
            problems.add(new ConfigProblem(IDLE_PATH, "rejected (" + ex.getMessage() + "), using the defaults"));
            return defaults;
        }
    }

    private static ThreadManagementSettings.AsyncCompute parseAsyncCompute(
        final @Nullable ConfigurationSection section,
        final ThreadManagementSettings.AsyncCompute fallback,
        final List<ConfigProblem> problems
    ) {
        if (section == null) {
            return fallback;
        }
        final ThreadManagementSettings.AsyncCompute.TickPressure pressure = parseTickPressure(
            readSection(section, "tick-pressure", TICK_PRESSURE_PATH, problems), fallback.tickPressure(), problems
        );
        return new ThreadManagementSettings.AsyncCompute(pressure);
    }

    private static ThreadManagementSettings.AsyncCompute.TickPressure parseTickPressure(
        final @Nullable ConfigurationSection section,
        final ThreadManagementSettings.AsyncCompute.TickPressure fallback,
        final List<ConfigProblem> problems
    ) {
        if (section == null) {
            return fallback;
        }
        final double lagFraction = readDouble(
            section, "enter-lag-fraction", fallback.enterLagFraction(),
            TICK_PRESSURE_PATH + ".enter-lag-fraction", problems
        );
        final double enterMinTps = readDouble(
            section, "enter-min-tps", fallback.enterMinTps(), TICK_PRESSURE_PATH + ".enter-min-tps", problems
        );
        final double exitMinTps = readDouble(
            section, "exit-min-tps", fallback.exitMinTps(), TICK_PRESSURE_PATH + ".exit-min-tps", problems
        );
        final int exitWindows = readInt(
            section, "exit-windows", fallback.exitWindows(), TICK_PRESSURE_PATH + ".exit-windows", problems
        );
        final int cooldown = readInt(
            section, "cooldown-seconds", fallback.cooldownSeconds(), TICK_PRESSURE_PATH + ".cooldown-seconds", problems
        );
        final int maxReserve = readInt(
            section, "max-reserve-cores", fallback.maxReserveCores(), TICK_PRESSURE_PATH + ".max-reserve-cores", problems
        );
        final int step = readInt(
            section, "step-cores", fallback.stepCores(), TICK_PRESSURE_PATH + ".step-cores", problems
        );
        try {
            return new ThreadManagementSettings.AsyncCompute.TickPressure(
                lagFraction, enterMinTps, exitMinTps, exitWindows, cooldown, maxReserve, step
            );
        } catch (final IllegalArgumentException ex) {
            problems.add(new ConfigProblem(TICK_PRESSURE_PATH, "rejected (" + ex.getMessage() + "), using defaults"));
            return fallback;
        }
    }

    private static ThreadManagementSettings.Metrics parseMetrics(
        final @Nullable ConfigurationSection section,
        final ThreadManagementSettings.Metrics fallback,
        final List<ConfigProblem> problems
    ) {
        if (section == null) {
            return fallback;
        }
        final boolean perPool = readBoolean(section, "per-pool", fallback.perPool(), METRICS_PATH + ".per-pool", problems);
        final boolean perThread = readBoolean(section, "per-thread", fallback.perThread(), METRICS_PATH + ".per-thread", problems);
        return new ThreadManagementSettings.Metrics(perPool, perThread);
    }

    private static boolean readBoolean(
        final ConfigurationSection section,
        final String key,
        final boolean fallback,
        final String path,
        final List<ConfigProblem> problems
    ) {
        final Object raw = section.get(key);
        if (raw == null) {
            return fallback;
        }
        if (raw instanceof Boolean value) {
            return value;
        }
        if (raw instanceof String text) {
            if ("true".equalsIgnoreCase(text.trim())) {
                return true;
            }
            if ("false".equalsIgnoreCase(text.trim())) {
                return false;
            }
        }
        problems.add(new ConfigProblem(path, "expected true or false, got '" + raw + "'; using " + fallback));
        return fallback;
    }

    private static int readInt(
        final ConfigurationSection section,
        final String key,
        final int fallback,
        final String path,
        final List<ConfigProblem> problems
    ) {
        final Object raw = section.get(key);
        if (raw == null) {
            return fallback;
        }
        if (raw instanceof Double || raw instanceof Float) {
            final double value = ((Number) raw).doubleValue();
            if (!Double.isFinite(value) || value != Math.rint(value)) {
                problems.add(new ConfigProblem(path, "expected a whole number, got " + raw + "; using " + fallback));
                return fallback;
            }
        }
        if (raw instanceof Number number) {
            final long value = number.longValue();
            if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                problems.add(new ConfigProblem(path, "out of range for a 32 bit integer, got " + raw + "; using " + fallback));
                return fallback;
            }
            return (int) value;
        }
        if (raw instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException _) {
                problems.add(new ConfigProblem(path, "expected a whole number, got '" + text + "'; using " + fallback));
                return fallback;
            }
        }
        problems.add(new ConfigProblem(path, "expected a whole number, got '" + raw + "'; using " + fallback));
        return fallback;
    }

    /**
     * Reads a whole number from an optional section and enforces its documented range.
     *
     * <p>A value outside {@code [min, max]} is reported and replaced by the fallback of that one key.
     * Accepting it would turn a soft tuning hint into a different behaviour: a local queue of 400 ticks
     * is the latency trap the affinity path works to avoid, and a catch-up cap of two million would let
     * one late region hold a permit for hours.
     *
     * @param section  section that holds the key, or {@code null} when the operator did not write it
     * @param key      key inside the section
     * @param fallback value to use when the key or the section is missing, or the value is out of range
     * @param min      smallest accepted value, inclusive
     * @param max      largest accepted value, inclusive
     * @param path     dotted path for the problem message
     * @param problems problem sink, appended to in place
     * @return the value, or the fallback
     */
    private static int readIntIn(
        final @Nullable ConfigurationSection section,
        final String key,
        final int fallback,
        final int min,
        final int max,
        final String path,
        final List<ConfigProblem> problems
    ) {
        if (section == null) {
            return fallback;
        }
        final int value = readInt(section, key, fallback, path, problems);
        if (value < min || value > max) {
            problems.add(new ConfigProblem(
                path, "expected a value in [" + min + ", " + max + "], got " + value + "; using " + fallback
            ));
            return fallback;
        }
        return value;
    }

    private static double readDouble(
        final ConfigurationSection section,
        final String key,
        final double fallback,
        final String path,
        final List<ConfigProblem> problems
    ) {
        final Object raw = section.get(key);
        if (raw == null) {
            return fallback;
        }
        if (raw instanceof Number number) {
            final double value = number.doubleValue();
            if (Double.isFinite(value)) {
                return value;
            }
        }
        if (raw instanceof String text) {
            try {
                final double value = Double.parseDouble(text.trim());
                if (Double.isFinite(value)) {
                    return value;
                }
            } catch (NumberFormatException _) {
                // falls through to the problem below
            }
        }
        problems.add(new ConfigProblem(path, "expected a number, got '" + raw + "'; using " + fallback));
        return fallback;
    }

    private static @Nullable ConfigurationSection readSection(
        final ConfigurationSection parent,
        final String key,
        final String path,
        final List<ConfigProblem> problems
    ) {
        final Object raw = parent.get(key);
        if (raw == null) {
            return null;
        }
        final ConfigurationSection section = parent.getConfigurationSection(key);
        if (section == null) {
            problems.add(new ConfigProblem(path, "expected a section, got '" + raw + "'; using defaults"));
        }
        return section;
    }

    private static void reportUnknownKeys(final ConfigurationSection root, final List<ConfigProblem> problems) {
        reportUnknownIn(root, SECTION, SETTINGS_KEYS, problems);
        reportUnknownIn(root.getConfigurationSection("resources"), RESOURCES_PATH, RESOURCE_KEYS, problems);
        final ConfigurationSection region = root.getConfigurationSection("region-execution");
        reportUnknownIn(region, REGION_PATH, REGION_KEYS, problems);
        if (region != null) {
            reportUnknownIn(region.getConfigurationSection("metrics"), REGION_METRICS_PATH, REGION_METRICS_KEYS, problems);
            final ConfigurationSection kairos = region.getConfigurationSection("kairos");
            reportUnknownIn(kairos, KAIROS_PATH, KAIROS_KEYS, problems);
            if (kairos != null) {
                reportUnknownIn(kairos.getConfigurationSection("catch-up"), CATCH_UP_PATH, CATCH_UP_KEYS, problems);
                reportUnknownIn(kairos.getConfigurationSection("steal"), STEAL_PATH, STEAL_KEYS, problems);
                reportUnknownIn(kairos.getConfigurationSection("affinity"), AFFINITY_PATH, AFFINITY_KEYS, problems);
                reportUnknownIn(kairos.getConfigurationSection("lease"), LEASE_PATH, LEASE_KEYS, problems);
                reportUnknownIn(
                    kairos.getConfigurationSection("metrics"), KAIROS_METRICS_PATH, KAIROS_METRICS_KEYS, problems
                );
                reportUnknownIn(
                    kairos.getConfigurationSection("idle-work"), IDLE_PATH, IDLE_KEYS, problems
                );
            }
        }
        final ConfigurationSection asyncCompute = root.getConfigurationSection("async-compute");
        reportUnknownIn(asyncCompute, ASYNC_COMPUTE_PATH, ASYNC_COMPUTE_KEYS, problems);
        if (asyncCompute != null) {
            reportUnknownIn(asyncCompute.getConfigurationSection("tick-pressure"), TICK_PRESSURE_PATH, TICK_PRESSURE_KEYS, problems);
        }
        reportUnknownIn(root.getConfigurationSection("metrics"), METRICS_PATH, METRICS_KEYS, problems);
    }

    private static void reportUnknownIn(
        final @Nullable ConfigurationSection section,
        final String path,
        final Set<String> known,
        final List<ConfigProblem> problems
    ) {
        if (section == null) {
            return;
        }
        for (final String key : section.getKeys(false)) {
            final String full = path + "." + key;
            if (known.contains(key) || ThreadsConfigSchema.isRetired(full)) {
                continue;
            }
            problems.add(new ConfigProblem(full, "unknown key, ignored"));
        }
    }
}
