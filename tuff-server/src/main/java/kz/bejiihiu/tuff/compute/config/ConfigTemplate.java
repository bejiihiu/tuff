package kz.bejiihiu.tuff.compute.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kz.bejiihiu.tuff.bars.BarsConfig;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.kairos.KairosIdleWork;
import kz.bejiihiu.tuff.threads.kairos.KairosKernel;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Access to the shipped {@code tuff.yml} template and the fallback writer for it.
 *
 * <p>The template lives on the classpath so the comments, ordering and defaults an administrator sees
 * are the exact bytes maintained in the repository. If it is ever missing from a build, a plain file
 * generated from the built-in defaults is written instead so the server still starts with a well
 * formed configuration.
 *
 * <p>That fallback has to describe the <b>whole</b> schema, not just the compute half: the thread
 * layer, the relief section, the info bars and the bStats consent are read from the same file. A
 * generated file that omitted them would still parse, because every section has defaults, but it would
 * no longer be the documented configuration - and the next reload would report a diff nobody made. The
 * config test pins the generated key set against the shipped template's key set for exactly that reason.
 */
final class ConfigTemplate {

    /**
     * Classpath location of the template, relative to the jar root.
     */
    static final String RESOURCE = "tuff/tuff.yml";

    /**
     * bStats id of an unconfigured server: no request, no thread, no folder. A consent, not a switch.
     */
    private static final int BSTATS_OFF = 0;

    private static final String THREAD_MANAGEMENT = "thread-management";
    private static final String RESOURCES = THREAD_MANAGEMENT + ".resources";
    private static final String REGION = THREAD_MANAGEMENT + ".region-execution";
    private static final String KAIROS = REGION + ".kairos";
    private static final String IDLE_WORK = KAIROS + ".idle-work";
    private static final String PRESSURE = THREAD_MANAGEMENT + ".async-compute.tick-pressure";

    private static final List<String> FALLBACK_HEADER = List.of(
        "Tuff - server configuration.",
        "",
        "The bundled template was not found on the classpath, so this file was generated from the",
        "built-in defaults. Every live section is here - thread-management, async-compute with its",
        "relief block, the info bars and the bstats consent - with the values the shipped template",
        "documents.",
        ""
    );

    private ConfigTemplate() {
    }

    /**
     * Writes the default configuration if the target does not exist yet, creating parent directories.
     *
     * @param file file to create
     * @throws IOException if the template cannot be read or the file cannot be written
     */
    static void writeDefault(final Path file) throws IOException {
        final Path absolute = file.toAbsolutePath();
        final Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        final byte[] template = readTemplate();
        if (template.length > 0) {
            Files.write(absolute, template);
            return;
        }
        Files.writeString(absolute, generate(), StandardCharsets.UTF_8);
    }

    /**
     * Reads the bundled template bytes.
     *
     * @return the template, or an empty array if the resource is not on the classpath
     * @throws IOException if the resource cannot be read
     */
    static byte[] readTemplate() throws IOException {
        try (InputStream stream = ConfigTemplate.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (stream == null) {
                return new byte[0];
            }
            return stream.readAllBytes();
        }
    }

    /**
     * Generates a configuration file from the built-in defaults.
     *
     * <p>Only used when the template resource is unavailable. The sections and the values are the
     * shipped ones: the compute tree comes from the parser's own flattening (so a key the parser
     * accepts can never be missing here), relief and its trigger from the same flattening, the thread
     * layer from {@link ThreadManagementSettings#defaults()} plus its Kairos knobs, and the bStats
     * consent last.
     *
     * @return file contents with a header and the canonical key order
     */
    static String generate() {
        final YamlConfiguration configuration = new YamlConfiguration();
        for (final Map.Entry<String, String> entry : leaves().entrySet()) {
            configuration.set(entry.getKey(), scalar(entry.getValue()));
        }

        final StringBuilder out = new StringBuilder();
        for (final String line : FALLBACK_HEADER) {
            if (line.isEmpty()) {
                out.append("#\n");
            } else {
                out.append("# ").append(line).append('\n');
            }
        }
        out.append('\n');
        out.append(configuration.saveToString());
        return out.toString();
    }

    /**
     * Renders every live leaf of the file as a dotted key.
     *
     * <p>Package visible so a test can compare it with the shipped template without writing a file
     * first.
     *
     * @return ordered map of dotted key to display value
     */
    static Map<String, String> leaves() {
        final Map<String, String> flat = new LinkedHashMap<>();
        flat.putAll(ComputeConfigParser.flatten(TuffComputeConfig.defaultSettings()));
        flat.putAll(ComputeConfigParser.flattenRelief(RegionReliefSettings.defaults()));
        flat.putAll(ComputeConfigParser.flattenTrigger(RegionReliefSettings.Trigger.defaults()));
        threadManagement(flat);
        planConsumers(flat);
        flat.putAll(BarsConfig.flatten(BarsConfig.defaults()));
        // the only network consent in the file; 0 keeps the server offline
        flat.put("bstats.plugin-id", Integer.toString(BSTATS_OFF));
        return flat;
    }

    /**
     * Adds the thread layer section.
     *
     * <p>{@link ThreadManagementSettings} owns the limits; the Kairos catch-up, affinity, lease and
     * idle-work knobs live in {@link KairosKernel} and {@link KairosIdleWork} because the scheduler
     * reads them itself. All three are rendered so the generated file matches the shipped key set.
     *
     * @param flat map to append to
     */
    private static void threadManagement(final Map<String, String> flat) {
        final ThreadManagementSettings settings = ThreadManagementSettings.defaults();
        final KairosKernel kernel = KairosKernel.defaults();
        final KairosIdleWork idle = KairosIdleWork.defaults();
        final ThreadManagementSettings.Resources resources = settings.resources();
        final ThreadManagementSettings.RegionExecution region = settings.regionExecution();
        final ThreadManagementSettings.RegionExecution.Kairos kairos = region.kairos();
        final ThreadManagementSettings.AsyncCompute.TickPressure pressure = settings.asyncCompute().tickPressure();
        final ThreadManagementSettings.Metrics metrics = settings.metrics();

        flat.put(RESOURCES + ".reserve-cores", Integer.toString(resources.reserveCores()));
        flat.put(RESOURCES + ".max-concurrent-tasks", Integer.toString(resources.maxConcurrentTasks()));
        flat.put(REGION + ".threads", Integer.toString(region.threads()));
        flat.put(REGION + ".metrics.jfr", Boolean.toString(region.metricsJfr()));
        flat.put(KAIROS + ".max-threads", Integer.toString(kairos.maxThreads()));
        flat.put(KAIROS + ".keep-alive-seconds", Integer.toString(kairos.keepAliveSeconds()));
        flat.put(KAIROS + ".spawn-rate-per-second", Integer.toString(kairos.spawnRatePerSecond()));
        flat.put(KAIROS + ".catch-up.cap-ticks", Integer.toString(kernel.catchUpCapTicks()));
        flat.put(KAIROS + ".catch-up.budget-millis", Integer.toString(kernel.catchUpBudgetMillis()));
        flat.put(KAIROS + ".steal.threshold-millis", Integer.toString(kernel.stealThresholdMillis()));
        flat.put(KAIROS + ".affinity.local-queue-size", Integer.toString(kernel.affinityQueueSize()));
        flat.put(KAIROS + ".lease.timeout-seconds", Long.toString(Math.round(kernel.leaseTimeoutMillis() / 1000.0d)));
        flat.put(KAIROS + ".metrics.jfr", Boolean.toString(kernel.jfr()));
        flat.put(IDLE_WORK + ".slice-millis", Integer.toString(idle.sliceMillis()));
        flat.put(IDLE_WORK + ".max-added-lag-millis", Integer.toString(idle.maxAddedLagMillis()));
        flat.put(IDLE_WORK + ".max-share-percent", Integer.toString(idle.maxSharePercent()));

        flat.put(PRESSURE + ".enter-lag-fraction", Double.toString(pressure.enterLagFraction()));
        flat.put(PRESSURE + ".enter-min-tps", Double.toString(pressure.enterMinTps()));
        flat.put(PRESSURE + ".exit-min-tps", Double.toString(pressure.exitMinTps()));
        flat.put(PRESSURE + ".exit-windows", Integer.toString(pressure.exitWindows()));
        flat.put(PRESSURE + ".cooldown-seconds", Integer.toString(pressure.cooldownSeconds()));
        flat.put(PRESSURE + ".max-reserve-cores", Integer.toString(pressure.maxReserveCores()));
        flat.put(PRESSURE + ".step-cores", Integer.toString(pressure.stepCores()));

        flat.put(THREAD_MANAGEMENT + ".metrics.per-pool", Boolean.toString(metrics.perPool()));
        flat.put(THREAD_MANAGEMENT + ".metrics.per-thread", Boolean.toString(metrics.perThread()));
    }

    /**
     * Adds the three consumer sections the shipped file documents as plan presets.
     *
     * <p>{@link ComputeSettings.Consumers#defaults()} carries no overrides, because an embedder has no
     * "chunk generation" consumer to presize. The shipped file does name them, so the fallback has to
     * render the same limits - a plain share of the pool each, refusing instead of evicting - or a
     * server started from it would give one consumer the whole pool.
     *
     * @param flat map to append to
     */
    private static void planConsumers(final Map<String, String> flat) {
        planConsumer(flat, "chunk-generation", "0.6");
        planConsumer(flat, "pathfinding", "0.3");
        planConsumer(flat, "ai-computation", "0.2");
    }

    private static void planConsumer(final Map<String, String> flat, final String id, final String share) {
        final String path = "async-compute.consumers." + id;
        flat.put(path + ".max-concurrent", share);
        flat.put(path + ".fair-share-weight", "1.0");
        flat.put(path + ".max-queued-tasks", "-1");
        flat.put(path + ".overflow-policy", "reject");
        flat.put(path + ".max-queue-wait-seconds", "0");
    }

    private static Object scalar(final String value) {
        if ("true".equals(value) || "false".equals(value)) {
            return Boolean.valueOf(value);
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException _) {
            // not an int
        }
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException _) {
            // not a long
        }
        try {
            return Double.valueOf(value);
        } catch (NumberFormatException _) {
            // not a double
        }
        return value;
    }
}
