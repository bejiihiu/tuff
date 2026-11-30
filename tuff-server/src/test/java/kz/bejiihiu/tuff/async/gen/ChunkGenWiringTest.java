package kz.bejiihiu.tuff.async.gen;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The install half of the generation rental, asserted against the code the build compiles.
 *
 * <p>The drain has a behavioural gate ({@link TuffChunkGenTest}), but the other half is not reachable
 * from a unit test: {@code TuffChunkGen.install} is only called by the chunk scheduler's constructor,
 * and the fallback it takes is a live Moonrise queue. So this gate reads the applied scheduler source
 * and the {@code 0026} patch - the two places that have to keep the hook - and requires the field, the
 * install call and the halt/isActive contract the chunk system relies on. Without it, deleting the
 * install line leaves every rental test green, because the tests build the adapter themselves.
 */
@DisplayName("chunk generation rental wiring")
class ChunkGenWiringTest {

    private static final String SCHEDULER =
        "ca/spottedleaf/moonrise/patches/chunk_system/scheduling/ChunkTaskScheduler.java";

    @Test
    @DisplayName("the applied chunk scheduler installs the rental instead of the bare Moonrise queue")
    void theAppliedSchedulerUsesTheRental() throws IOException, URISyntaxException {
        final Path applied = serverDir().resolve("src").resolve("minecraft").resolve("java");
        assertTrue(Files.isDirectory(applied), "applied sources are missing; run applyAllPatches first");

        final String scheduler = Files.readString(applied.resolve(SCHEDULER));
        assertContains(scheduler, "public final kz.bejiihiu.tuff.async.gen.ChunkGenExecutor parallelGenExecutor;",
            "the generation executor field must be the rental adapter");
        assertContains(scheduler, "this.parallelGenExecutor = kz.bejiihiu.tuff.async.gen.TuffChunkGen.install(",
            "the scheduler must install the rental, not Moonrise's queue");
        assertContains(scheduler, "new AreaDependentQueue(this.parallelGenExecutor,",
            "the ordered area queue must wrap the installed executor");
        assertContains(scheduler, "this.parallelGenExecutor.halt();",
            "the chunk system halt must reach the adapter");
        assertContains(scheduler, "!this.parallelGenExecutor.isActive()",
            "the chunk system halt wait must see rented bodies");
    }

    @Test
    @DisplayName("the patch file still carries the install and the drain")
    void thePatchCarriesTheHooks() throws IOException, URISyntaxException {
        final Path features = serverDir().resolve("minecraft-patches").resolve("features");
        final Path patch;
        try (Stream<Path> files = Files.list(features)) {
            patch = files.filter(file -> file.getFileName().toString().startsWith("0026-Tuff-")).findFirst()
                .orElseThrow(() -> new AssertionError("the 0026 chunk generation patch is missing from " + features));
        }

        final List<String> lines = Files.readAllLines(patch);
        final String joined = String.join("\n", lines);
        assertContains(joined, "kz.bejiihiu.tuff.async.gen.TuffChunkGen.install(",
            "the install hook must be in the patch");
        assertContains(joined, "kz.bejiihiu.tuff.async.gen.ChunkGenExecutor parallelGenExecutor;",
            "the field type must be in the patch");
        assertContains(joined, "TuffChunkGen.awaitRentalDrain(",
            "the drain hook must be in the patch");
    }

    private static void assertContains(final String text, final String needle, final String why) {
        assertTrue(text.contains(needle), why + " (missing: " + needle + ")");
    }

    private static Path serverDir() throws URISyntaxException {
        final Path classes = Path.of(
            ChunkGenWiringTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()
        );
        // tuff-server/build/classes/java/test -> tuff-server
        return classes.getParent().getParent().getParent().getParent();
    }
}
