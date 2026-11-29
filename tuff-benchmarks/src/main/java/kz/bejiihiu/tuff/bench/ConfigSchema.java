package kz.bejiihiu.tuff.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The shipped {@code tuff.yml} schema, as the stand checks it.
 *
 * <p>The harness cannot put the server module on its classpath - {@code tuff-server} is a patched
 * Paper build, not a library - so the parser itself is out of reach. The next best thing is the file
 * the parser reads: the shipped {@code tuff.yml} is the single source of truth for which keys exist,
 * and a generated config is valid exactly when every leaf it writes appears there.
 *
 * <p>The second half of the check is a list of keys the product deleted with the always-on refactor.
 * A deleted key is not "an unknown key with a warning" any more: the parser ignores it silently, so a
 * stand that still wrote {@code kairos.elastic} would look healthy and measure something else. Every
 * one of those keys is refused by name.
 */
final class ConfigSchema {

    /** Shipped schema, relative to the repository root. */
    static final String SCHEMA_RELATIVE = "tuff-server/src/main/resources/tuff/tuff.yml";

    /** System property that points at the schema when the harness runs outside the checkout. */
    static final String SCHEMA_PROPERTY = "tuff.bench.schema";

    /**
     * Keys the product removed in the always-on refactor.
     *
     * <p>Writing one of these is a defect in the stand, not an operator mistake: the key does nothing,
     * so the run would quietly measure the default behaviour while its label claims otherwise.
     */
    static final List<String> REMOVED = List.of(
        "thread-management.enabled",
        "thread-management.resources.cpu-aware",
        "thread-management.resources.load-shedding",
        "thread-management.lifecycle.centralized-thread-factory",
        "thread-management.lifecycle.monitor-threads",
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
        "thread-management.execution-pools.network.managed",
        "thread-management.execution-pools.network.preserve-specialization",
        "thread-management.execution-pools.chunk-system.managed",
        "thread-management.execution-pools.chunk-system.preserve-specialization",
        "thread-management.execution-pools.compute.managed",
        "thread-management.execution-pools.compute.preserve-specialization",
        "thread-management.metrics.enabled",
        "async-compute.enabled",
        "async-compute.scheduling.work-stealing",
        "async-compute.scheduling.priority-aging",
        "async-compute.consumers.default.enabled",
        "async-compute.consumers.chunk-generation.enabled",
        "async-compute.consumers.pathfinding.enabled",
        "async-compute.consumers.ai-computation.enabled",
        "async-compute.metrics.enabled",
        "async-compute.metrics.sample-cpu",
        "async-compute.adaptive.enabled",
        "async-compute.lanes.virtual.enabled",
        "async-compute.lanes.virtual.low-priority",
        "async-compute.lanes.virtual.normal-spill",
        "async-compute.relief.enabled",
        "async-compute.relief.consumer.enabled",
        "async-compute.relief.trigger.enabled"
    );

    /** Consumer ids are free, so a retired consumer switch is recognised by its suffix. */
    private static final String CONSUMER_PREFIX = "async-compute.consumers.";

    private static final String CONSUMER_SUFFIX = ".enabled";

    private ConfigSchema() {
    }

    /**
     * Finds the shipped schema file.
     *
     * @return absolute path of {@code tuff.yml}
     * @throws IOException if the property points nowhere or the checkout cannot be found
     */
    static Path locate() throws IOException {
        final String configured = System.getProperty(SCHEMA_PROPERTY, "");
        if (!configured.isBlank()) {
            final Path file = Path.of(configured).toAbsolutePath();
            if (!Files.isRegularFile(file)) {
                throw new IOException("-D" + SCHEMA_PROPERTY + '=' + configured + " is not a file");
            }
            return file;
        }
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            final Path candidate = current.resolve(SCHEMA_RELATIVE);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        throw new IOException(
            "cannot find " + SCHEMA_RELATIVE + " above " + Path.of("").toAbsolutePath()
                + "; run the check from inside the checkout or set -D" + SCHEMA_PROPERTY + "=<path>"
        );
    }

    /**
     * Returns every leaf of a YAML document as a dotted path.
     *
     * <p>Only the shape this schema uses is understood: nested maps of scalar leaves, comments and
     * blank lines. Anything else is a malformed file and throws instead of being guessed at.
     *
     * @param yaml document text
     * @return leaf paths in file order
     */
    static Set<String> leaves(final String yaml) {
        final Set<String> leaves = new LinkedHashSet<>();
        final List<String> names = new ArrayList<>();
        final List<Integer> indents = new ArrayList<>();
        for (final String rawLine : yaml.lines().toList()) {
            final String line = stripComment(rawLine);
            if (line.isBlank()) {
                continue;
            }
            final int indent = indentOf(line);
            final String trimmed = line.strip();
            final int colon = trimmed.indexOf(':');
            if (colon <= 0) {
                throw new IllegalArgumentException("not a mapping line: '" + rawLine.strip() + '\'');
            }
            final String name = trimmed.substring(0, colon).strip();
            final String value = trimmed.substring(colon + 1).strip();
            while (!indents.isEmpty() && indents.getLast() >= indent) {
                indents.removeLast();
                names.removeLast();
            }
            if (value.isEmpty()) {
                indents.addLast(indent);
                names.addLast(name);
                continue;
            }
            final StringBuilder path = new StringBuilder();
            for (final String parent : names) {
                path.append(parent).append('.');
            }
            path.append(name);
            if (!leaves.add(path.toString())) {
                throw new IllegalArgumentException("duplicate key: '" + path + '\'');
            }
        }
        return leaves;
    }

    /**
     * Reports every leaf of a generated config that the product does not accept.
     *
     * @param yaml   generated config text
     * @param schema leaves of the shipped schema
     * @return one line per violation, empty when the config is valid
     */
    static List<String> violations(final String yaml, final Set<String> schema) {
        final List<String> violations = new ArrayList<>();
        for (final String path : leaves(yaml)) {
            if (isRemoved(path)) {
                violations.add("removed key: " + path + " (deleted with the always-on refactor)");
            } else if (!schema.contains(path)) {
                violations.add("not in the shipped schema: " + path);
            }
        }
        return List.copyOf(violations);
    }

    /**
     * Checks whether a leaf was deleted from the product.
     *
     * @param path dotted leaf path
     * @return {@code true} when the key no longer exists
     */
    static boolean isRemoved(final String path) {
        if (REMOVED.contains(path)) {
            return true;
        }
        return path.startsWith(CONSUMER_PREFIX) && path.endsWith(CONSUMER_SUFFIX);
    }

    private static String stripComment(final String line) {
        final int hash = line.indexOf('#');
        return hash < 0 ? line : line.substring(0, hash);
    }

    private static int indentOf(final String line) {
        int indent = 0;
        while (indent < line.length() && line.charAt(indent) == ' ') {
            ++indent;
        }
        return indent;
    }
}
