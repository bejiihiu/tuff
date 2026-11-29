package kz.bejiihiu.tuff.update;

import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The parsing and ordering rules the update check stands on.
 */
@Timeout(10)
class TuffVersionTest {

    @Test
    void aReleaseTagParsesWithoutAChannel() {
        final TuffVersion version = TuffVersion.parse("v26.3.build.42").orElseThrow();

        assertEquals("26.3", version.minecraftVersion());
        assertEquals(42, version.buildNumber());
        assertEquals(Optional.empty(), version.channel());
        assertFalse(version.isPrerelease());
    }

    @Test
    void aGradleVersionCarriesTheChannel() {
        final TuffVersion version = TuffVersion.parse("26.3.build.42-stable").orElseThrow();

        assertEquals(Optional.of("stable"), version.channel());
        assertFalse(version.isPrerelease());
    }

    @Test
    void aBetaTagIsAPrerelease() {
        assertTrue(TuffVersion.parse("v26.3.build.42-beta").orElseThrow().isPrerelease());
        assertTrue(TuffVersion.parse("v26.3.build.42-rc1").orElseThrow().isPrerelease());
    }

    @Test
    void aMinecraftLineWithItsOwnSuffixStillParses() {
        final TuffVersion version = TuffVersion.parse("1.20.2-pre2.build.7-beta").orElseThrow();

        assertEquals("1.20.2-pre2", version.minecraftVersion());
        assertEquals(7, version.buildNumber());
        assertEquals(Optional.of("beta"), version.channel());
    }

    @Test
    void aLocalSnapshotIsNotAVersion() {
        assertEquals(Optional.empty(), TuffVersion.parse("26.3.local-SNAPSHOT"));
    }

    @Test
    void arbitraryTagsAreNotVersions() {
        assertEquals(Optional.empty(), TuffVersion.parse("release-notes"));
        assertEquals(Optional.empty(), TuffVersion.parse("v26.3"));
        assertEquals(Optional.empty(), TuffVersion.parse(""));
    }

    @Test
    void aBiggerBuildNumberIsNewer() {
        final TuffVersion older = TuffVersion.parse("v26.3.build.42").orElseThrow();
        final TuffVersion newer = TuffVersion.parse("v26.3.build.43").orElseThrow();

        assertTrue(newer.compareOrder(older) > 0);
        assertTrue(older.compareOrder(newer) < 0);
    }

    @Test
    void stableOutranksTheBetaOfTheSameNumber() {
        final TuffVersion beta = TuffVersion.parse("v26.3.build.42-beta").orElseThrow();
        final TuffVersion stable = TuffVersion.parse("v26.3.build.42-stable").orElseThrow();
        final TuffVersion release = TuffVersion.parse("v26.3.build.42-release").orElseThrow();

        assertTrue(stable.compareOrder(beta) > 0);
        assertTrue(beta.compareOrder(stable) < 0);
        assertEquals(0, stable.compareOrder(release));
    }

    @Test
    void aTagWithoutASuffixIsNotNewerThanTheSameStableBuild() {
        // release tags look like v26.3.build.42 while the jar says 26.3.build.42-stable; the unsuffixed
        // tag must not look newer, otherwise every release would be reported as an update
        final TuffVersion tag = TuffVersion.parse("v26.3.build.42").orElseThrow();
        final TuffVersion stable = TuffVersion.parse("26.3.build.42-stable").orElseThrow();

        assertTrue(stable.compareOrder(tag) > 0);
        assertTrue(tag.compareOrder(stable) < 0);
    }

    @Test
    void anUnversionedLocalBuildCannotBeOrdered() {
        final LocalBuild local = new LocalBuild("26.3", OptionalInt.empty(), Optional.of("26.3.local-SNAPSHOT"), "26.3-DEV-abc1234");

        assertTrue(local.ordered().isEmpty());
    }

    @Test
    void theBuildNumberAloneOrdersAnOlderJar() {
        final LocalBuild local = new LocalBuild("26.3", OptionalInt.of(42), Optional.empty(), "26.3-42-abc1234");

        final TuffVersion version = local.ordered().orElseThrow();
        assertEquals(42, version.buildNumber());
        assertEquals(Optional.empty(), version.channel());
    }
}
