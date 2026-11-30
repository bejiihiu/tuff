package kz.bejiihiu.tuff.bars;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two Folia rules that are easiest to break by accident, as a gate instead of a comment.
 *
 * <p>First, no bar path may create a thread: a bare thread has none of the region ownership a player read
 * needs, and this package runs inside the server where such a thread would be a leak nobody watches.
 *
 * <p>Second, the only places that may name a scheduler are the three that exist for exactly that:
 * {@link RamSampler} (the shared async scheduler, because JMX is read once for everybody),
 * {@link PlayerBarTicker} (the player's entity scheduler, the thread that owns them) and
 * {@link BarsBootstrap} (the global region scheduler, which only compares the online list with the running
 * tasks). A fourth place naming any of them is the regression this test is here to catch.
 *
 * <p>{@link BarServiceTest} proves the other half - that every metric read happens inside the player task -
 * by running the real service against a recording ticker.
 */
class BarThreadingTest {

    private static final String PACKAGE_PATH = "tuff-server/src/main/java/kz/bejiihiu/tuff/bars";

    private static final Map<String, List<String>> ALLOWED = allowed();

    private static final List<String> FORBIDDEN = List.of(
        "new Thread(",
        "Thread.ofPlatform(",
        "Thread.ofVirtual(",
        "Executors.",
        "new ThreadPoolExecutor",
        "new ForkJoinPool",
        "CompletableFuture",
        "Bukkit.getScheduler(",
        "getRegionScheduler(",
        "runOnOwnedRegion",
        ".getScheduler().run",
        ".getScheduler().runDelayed",
        ".getScheduler().runAtFixedRate",
        "getAsyncScheduler()",
        "getGlobalRegionScheduler()"
    );

    @Test
    void noBarFileCreatesAThreadOrPicksASchedulerOfItsOwn() throws IOException {
        final Path directory = repoRoot().resolve(PACKAGE_PATH);
        assertTrue(Files.isDirectory(directory), "the package must exist: " + directory);

        final List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(directory)) {
            for (final Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                final String name = file.getFileName().toString();
                final List<String> allowedHere = ALLOWED.getOrDefault(name, List.of());
                final List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int index = 0; index < lines.size(); index++) {
                    final String line = lines.get(index);
                    for (final String token : FORBIDDEN) {
                        if (line.contains(token) && !allowedHere.contains(token)) {
                            violations.add(name + ":" + (index + 1) + ": " + token);
                        }
                    }
                }
            }
        }

        assertTrue(violations.isEmpty(),
            () -> "a bar path created a thread or scheduled outside the ticker seam:\n" + String.join("\n", violations));
    }

    @Test
    void theServiceItselfNamesNoSchedulerAtAll() throws IOException {
        final String source = Files.readString(
            repoRoot().resolve(PACKAGE_PATH).resolve("BarService.java"), StandardCharsets.UTF_8);

        assertFalse(source.contains("EntityScheduler"), "the service goes through the BarTicker seam");
        assertFalse(source.contains("ScheduledTask"), "the service holds a handle, not a task");
        assertFalse(source.contains("org.bukkit.plugin"), "the service does not need a task owner");
    }

    @Test
    void everyAllowedSchedulerMentionIsStillNeeded() {
        for (final Map.Entry<String, List<String>> entry : ALLOWED.entrySet()) {
            assertFalse(entry.getValue().isEmpty(), entry.getKey() + " has an empty exception, remove the entry");
        }
        assertEqualsSet(List.of("RamSampler.java", "PlayerBarTicker.java", "BarsBootstrap.java"), ALLOWED.keySet());
    }

    private static Map<String, List<String>> allowed() {
        final Map<String, List<String>> allowed = new LinkedHashMap<>();
        // the heap is one process wide number: one async sample beats a management bean call per region
        allowed.put("RamSampler.java", List.of("getAsyncScheduler()"));
        // the player's own task queue is the only thread where their state may be touched
        allowed.put("PlayerBarTicker.java", List.of(
            ".getScheduler().run",
            ".getScheduler().runAtFixedRate"
        ));
        // the reconcile loop: global region thread, compares the online list with the running tasks
        allowed.put("BarsBootstrap.java", List.of("getGlobalRegionScheduler()"));
        return Map.copyOf(allowed);
    }

    private static void assertEqualsSet(final List<String> expected, final Set<String> actual) {
        assertTrue(actual.containsAll(expected) && expected.containsAll(actual),
            () -> "the exception list must name exactly the three scheduler seams, got " + actual);
    }

    private static Path repoRoot() {
        try {
            Path candidate = Paths.get(
                BarThreadingTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            for (int lookup = 0; lookup < 8 && candidate != null; lookup++) {
                if (Files.isRegularFile(candidate.resolve("settings.gradle.kts"))
                    && Files.isDirectory(candidate.resolve("tuff-threads"))) {
                    return candidate;
                }
                candidate = candidate.getParent();
            }
        } catch (final URISyntaxException ex) {
            throw new IllegalStateException("cannot locate the test classes", ex);
        }
        throw new IllegalStateException("cannot find the repository root");
    }
}
