package kz.bejiihiu.tuff.maps;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards what the patch was allowed to touch.
 *
 * <p>The colour picker is the only thing that may differ: the map packet, the {@code synchronized} data
 * guard, the {@code step & 15} rotation and the per pixel banner check have to stay in the shipped method,
 * and the multiset must be gone. Nothing in a JUnit thread can call {@code MapItem.update} - it needs a
 * loaded level - so this reads the applied source, which is what the build compiles. Without the applied
 * layer the check is skipped rather than red.
 */
@Timeout(120)
class MapPatchContractTest {

    private static final String MAP_ITEM_SOURCE = "tuff-server/src/minecraft/java/net/minecraft/world/item/MapItem.java";

    @Test
    void theBandCountsInTheTallyAndNotInAMultiset() throws IOException {
        final String source = read(MAP_ITEM_SOURCE);

        assertEquals(1, count(source, "new kz.bejiihiu.tuff.maps.MapColorTally()"), "one tally per update");
        assertEquals(1, count(source, "tuffColorTally.reset()"), "one reset per pixel");
        assertEquals(3, count(source, "tuffColorTally.add("), "three sample sites: dirt, stone and the column");
        assertEquals(1, count(source, "tuffColorTally.dominant()"), "one winner per pixel");

        assertFalse(source.contains("LinkedHashMultiset"), "the multiset must be gone");
        assertFalse(source.contains("copyHighestCountFirst"), "the sorted copy must be gone");
        assertFalse(source.contains("com.google.common.collect.Multisets"), "and its import");
        assertFalse(source.contains("com.google.common.collect.Iterables"), "and the getFirst call's import");
    }

    @Test
    void thePacketTheGuardTheRotationAndTheBannerCheckAreUntouched() throws IOException {
        final String source = read(MAP_ITEM_SOURCE);

        // the same guard text appears in renderBiomePreviewMap as well, so this only says it is still here
        assertTrue(source.contains("synchronized (data) { // Folia - make map data thread-safe"), "the data guard");
        assertEquals(1, count(source, "holdingPlayer.step++;"), "the holder step");
        assertEquals(1, count(source, "(imgX & 15) == (holdingPlayer.step & 15) || foundConsecutiveChanges"),
            "the rotation and the cascade predicate");
        assertEquals(1, count(source, "foundConsecutiveChanges |= data.updateColor(imgX, imgY, color.getPackedId(brightness));"),
            "the write that reports a change");
        assertEquals(1, count(source, "data.checkBanners(level, blockPos.getX(), blockPos.getZ());"),
            "the banner check stays where it was, per pixel");
        assertEquals(1, count(source, "color.getPackedId(brightness)"), "the stored byte is still id and brightness");
        assertTrue(source.contains("private final kz.bejiihiu.tuff.maps.MapColorTally tuffColorTally")
                || source.contains("final kz.bejiihiu.tuff.maps.MapColorTally tuffColorTally"),
            "the tally is created once per update entry");
    }

    private static String read(final String relative) throws IOException {
        final Path file = repoRoot().resolve(relative);
        Assumptions.assumeTrue(Files.isRegularFile(file), "applied source not present: " + file);
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private static int count(final String haystack, final String needle) {
        int found = 0;
        int from = 0;
        while ((from = haystack.indexOf(needle, from)) >= 0) {
            found++;
            from += needle.length();
        }
        return found;
    }

    private static Path repoRoot() {
        final Path fromClasses = fromClassLocation();
        if (fromClasses != null) {
            return fromClasses;
        }
        for (final String entry : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            final Path found = findRoot(Paths.get(entry).toAbsolutePath());
            if (found != null) {
                return found;
            }
        }
        throw new IllegalStateException("cannot find the repository root from the class path");
    }

    private static Path fromClassLocation() {
        try {
            final Path location = Paths.get(
                MapPatchContractTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()
            );
            return findRoot(location);
        } catch (URISyntaxException | RuntimeException _) {
            return null;
        }
    }

    private static Path findRoot(final Path start) {
        Path candidate = start;
        for (int lookup = 0; lookup < 10 && candidate != null; lookup++) {
            if (Files.isRegularFile(candidate.resolve("settings.gradle.kts"))
                && Files.isDirectory(candidate.resolve("tuff-server"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        return null;
    }
}
