package kz.bejiihiu.tuff.async.redstone;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The patch hooks, asserted against the sources under test.
 *
 * <p>The memo itself is a class in {@code tuff-server}; the two calls that put it in the read path and the two
 * that publish writes live in patched server sources. Without this gate, deleting those calls leaves every
 * memo test green, because the tests drive the memo directly. So this test reads the applied server sources
 * (the code the build actually compiles) and the {@code 0024} patch file and requires the exact hook lines:
 *
 * <ul>
 *   <li>{@code Level.getBlockState}: ask the region state for a remembered read, remember a chunk read;</li>
 *   <li>{@code Level.setBlock}: publish the state it just wrote;</li>
 *   <li>{@code LevelHelper.setWireState}: publish Alternate Current's direct section write;</li>
 *   <li>{@code CollectingNeighborUpdater.runUpdates}: open the memo and close it in the {@code finally};</li>
 *   <li>{@code NeighborUpdater.executeUpdate}: the physics-event guard and its counter;</li>
 *   <li>{@code RegionizedWorldData}: the region-local state field.</li>
 * </ul>
 *
 * <p>The patch file is the second half: the applied tree is generated from it, but a patch that lost the hooks
 * would silently produce a tree without them on the next {@code applyAllPatches}.
 */
@AllFeatures
@DisplayName("redstone patch wiring")
class RedstoneWiringTest {

    @Test
    @DisplayName("the applied sources carry every redstone hook")
    void appliedSourcesCarryTheHooks() throws IOException, URISyntaxException {
        final Path applied = serverDir().resolve("src").resolve("minecraft").resolve("java");
        assertTrue(Files.isDirectory(applied), "applied sources are missing; run applyAllPatches first");

        final String level = Files.readString(applied.resolve("net/minecraft/world/level/Level.java"));
        assertContains(level, "RedstoneRegionState.of(tuffWorldData)", "Level.getBlockState must resolve the region state");
        assertContains(level, "tuffRedstone.readMemo(pos)", "Level.getBlockState must answer remembered reads");
        assertContains(level, "tuffRedstone.rememberRead(this, pos, tuffState)", "Level.getBlockState must remember owned reads");
        assertContains(level, "RedstoneRegionState.publishWrite(worldData, pos, newState)", "Level.setBlock must publish its write");
        assertContains(level, "crossRegionDrop(this, relativePos, \"comparator update\")", "the comparator drop must be counted");

        final String helper = Files.readString(applied.resolve("alternate/current/wire/LevelHelper.java"));
        assertContains(helper, "publishWrite(level.getCurrentWorldData(), pos, state)", "the direct section write must be published");

        final String updater = Files.readString(applied.resolve("net/minecraft/world/level/redstone/CollectingNeighborUpdater.java"));
        assertContains(updater, "tuffRedstone.beginCascade()", "the cascade must open the memo");
        assertContains(updater, "tuffRedstone.endCascade()", "the cascade must close the memo in its finally");
        assertContains(updater, "RedstoneMetrics.cascade(this.count)", "the cascade counter must survive the finally");
        assertContains(updater, "crossRegionDrop(level, neighborPos, \"neighbour update\")", "the neighbour drop must be counted");
        assertContains(updater, "RedstoneMetrics.unloadedDrop()", "the unloaded drop must be counted");

        final String neighbour = Files.readString(applied.resolve("net/minecraft/world/level/redstone/NeighborUpdater.java"));
        assertContains(neighbour, "if (shouldCallPhysicsEvent(level))", "executeUpdate must guard the event");
        assertContains(neighbour, "RedstoneMetrics.physicsEventSkipped()", "the skipped event must be counted");

        final String data = Files.readString(applied.resolve("io/papermc/paper/threadedregions/RegionizedWorldData.java"));
        assertContains(data, "RedstoneRegionState tuffRedstone", "the region must own the memo and the drop flag");

        final String turbo = Files.readString(applied.resolve("io/papermc/paper/redstone/RedstoneWireTurbo.java"));
        assertContains(turbo, "crossRegionDrop(worldIn, upd.self, \"wire walk\")", "the wire walk skip must be counted");
    }

    @Test
    @DisplayName("the patch file still carries the whole feature")
    void patchCarriesTheFeature() throws IOException, URISyntaxException {
        final Path features = serverDir().resolve("minecraft-patches").resolve("features");
        final Path patch;
        try (Stream<Path> files = Files.list(features)) {
            patch = files.filter(file -> file.getFileName().toString().startsWith("0024-Tuff-")).findFirst()
                .orElseThrow(() -> new AssertionError("the 0024 redstone patch is missing from " + features));
        }

        final List<String> text = Files.readAllLines(patch);
        final String joined = String.join("\n", text);
        assertContains(joined, "shouldCallPhysicsEvent", "the guard must be in the patch");
        assertContains(joined, "beginCascade", "opening the memo must be in the patch");
        assertContains(joined, "endCascade", "closing the memo must be in the patch");
        assertContains(joined, "crossRegionDrop", "the ownership counters must be in the patch");
        assertContains(joined, "publishWrite", "the write-through must be in the patch");
        assertContains(joined, "tuffRedstone", "the region field must be in the patch");
    }

    private static void assertContains(final String text, final String needle, final String why) {
        assertTrue(text.contains(needle), why + " (missing: " + needle + ")");
    }

    private static Path serverDir() throws URISyntaxException {
        final Path classes = Path.of(RedstoneWiringTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        // tuff-server/build/classes/java/test -> tuff-server
        return classes.getParent().getParent().getParent().getParent();
    }
}
