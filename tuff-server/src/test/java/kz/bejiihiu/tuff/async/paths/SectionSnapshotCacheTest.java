package kz.bejiihiu.tuff.async.paths;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate of the section snapshot cache: it reuses copies across requests and ticks, it stops reusing
 * the moment the region changes a section, and a snapshot never reads the world it came from.
 */
@AllFeatures
@DisplayName("section snapshot cache")
class SectionSnapshotCacheTest {

    private static final int MIN_Y = -64;
    private static final int HEIGHT = 384;

    private static PalettedContainerFactory factory;

    @BeforeAll
    static void registries() {
        factory = PalettedContainerFactory.create(RegistryHelper.registryAccess());
    }

    @Test
    @DisplayName("a copy is reused by the next request in the same lifetime")
    void copiesAreReusedWithinTheLifetime() {
        final SnapshotGrid grid = this.floor(0, 0);
        final SectionSnapshotCache cache = new SectionSnapshotCache();

        final SectionSnapshotCache.Snapshot first = cache.capture(grid, 0, 0, 0, 0, 100L);
        assertNotNull(first, "the first capture must fit the budget");
        assertTrue(first.sectionsCopied() > 0, "the first capture copies something");
        assertEquals(0, first.sectionsReused(), "nothing is cached yet");

        final SectionSnapshotCache.Snapshot second = cache.capture(grid, 0, 0, 0, 0, 110L);
        assertNotNull(second, "the second capture must fit too");
        assertEquals(0, second.sectionsCopied(), "the second capture copies nothing: the cache serves it");
        assertTrue(second.sectionsReused() > 0, "the second capture reuses the copies");
        assertEquals(Blocks.STONE.defaultBlockState(), second.getBlockState(0, -61, 0), "the reused copy answers");
    }

    @Test
    @DisplayName("a block update drops exactly the section it landed in")
    void aBlockUpdateInvalidatesItsSection() {
        final SnapshotGrid grid = this.floor(0, 0);
        final SectionSnapshotCache cache = new SectionSnapshotCache();
        assertNotNull(cache.capture(grid, 0, 0, 0, 0, 100L));

        // the world moves, and the region reports it the way it reports every block update
        grid.set(3, -60, 3, Blocks.GOLD_BLOCK.defaultBlockState());
        cache.invalidate(SnapshotGrid.at(3, -60, 3));

        final SectionSnapshotCache.Snapshot after = cache.capture(grid, 0, 0, 0, 0, 101L);
        assertNotNull(after);
        assertEquals(1, after.sectionsCopied(), "the touched section is copied again");
        assertEquals(Blocks.GOLD_BLOCK.defaultBlockState(), after.getBlockState(3, -60, 3), "the new state is visible");
    }

    @Test
    @DisplayName("a snapshot does not follow the world it came from")
    void aSnapshotNeverReadsTheLiveWorldAgain() {
        final SnapshotGrid grid = this.floor(0, 0);
        final SectionSnapshotCache cache = new SectionSnapshotCache();
        final SectionSnapshotCache.Snapshot snapshot = cache.capture(grid, 0, 0, 0, 0, 100L);
        assertNotNull(snapshot);

        // the region keeps mutating the section after the capture, which is exactly what a worker
        // would race with if the snapshot held the live container
        grid.set(0, -60, 0, Blocks.LAVA.defaultBlockState());

        assertEquals(Blocks.STONE.defaultBlockState(), snapshot.getBlockState(0, -61, 0), "the copy is frozen");
        assertEquals(Blocks.STONE.defaultBlockState().getFluidState(), snapshot.getFluidState(0, -61, 0));
    }

    @Test
    @DisplayName("a copy older than the lifetime is not served again")
    void anExpiredCopyIsTakenAgain() {
        final SnapshotGrid grid = this.floor(0, 0);
        final SectionSnapshotCache cache = new SectionSnapshotCache();
        assertNotNull(cache.capture(grid, 0, 0, 0, 0, 100L));

        final SectionSnapshotCache.Snapshot stale = cache.capture(
            grid, 0, 0, 0, 0, 100L + SectionSnapshotCache.SECTION_LIFETIME_TICKS + 1L);
        assertNotNull(stale);
        assertTrue(stale.sectionsCopied() > 0, "an expired section is copied again");
        assertEquals(0, stale.sectionsReused(), "nothing of the old copy is served");
    }

    @Test
    @DisplayName("an unloaded chunk is air for a state read and null for a loaded read")
    void anUnloadedChunkIsNotAir() {
        final SnapshotGrid grid = this.floor(0, 0);
        final SectionSnapshotCache cache = new SectionSnapshotCache();
        final SectionSnapshotCache.Snapshot snapshot = cache.capture(grid, 0, 0, 1, 0, 100L);
        assertNotNull(snapshot);

        assertEquals(Blocks.AIR.defaultBlockState(), snapshot.getBlockState(20, -60, 0), "a state read answers air");
        assertNull(snapshot.getBlockStateIfLoaded(20, -60, 0), "a loaded read answers null, which the search reads as blocked");
        assertEquals(Blocks.AIR.defaultBlockState(), snapshot.getBlockState(0, 400, 0), "outside the world is air");
        assertNotNull(snapshot.getBlockStateIfLoaded(0, 400, 0), "outside the world is air even for a loaded read");
    }

    @Test
    @DisplayName("the border in a snapshot does not move")
    void theBorderIsFrozen() {
        final SnapshotGrid grid = this.floor(0, 0);
        grid.liveBorder().setCenter(0.0, 0.0);
        grid.liveBorder().setSize(1000.0);
        final SectionSnapshotCache cache = new SectionSnapshotCache();
        final SectionSnapshotCache.Snapshot snapshot = cache.capture(grid, 0, 0, 0, 0, 100L);
        assertNotNull(snapshot);

        grid.liveBorder().setSize(32.0);
        assertEquals(1000.0, snapshot.border().getSize(), 1.0e-6, "the snapshot keeps the size it captured");
        assertTrue(snapshot.border().isWithinBounds(400.0, 0.0), "and the conclusion drawn from it");
    }

    @Test
    @DisplayName("a cube that would copy more than the per request budget refuses")
    void anOversizedCaptureRefuses() {
        // twenty-four chunks of twenty-four filled sections is well over the per request budget
        final SnapshotGrid grid = new SnapshotGrid(factory, MIN_Y, HEIGHT);
        for (int chunkX = 0; chunkX < 24; chunkX++) {
            grid.load(chunkX, 0);
            for (int section = 0; section < 24; section++) {
                grid.set(chunkX * 16, MIN_Y + section * 16, 0, Blocks.STONE.defaultBlockState());
            }
        }
        final SectionSnapshotCache cache = new SectionSnapshotCache();
        assertNull(cache.capture(grid, 0, 0, 23, 0, 100L), "a capture over the budget must refuse, not wait");
        assertEquals(512, cache.size(), "it copies up to the budget and then stops");
    }

    @Test
    @DisplayName("the cache keeps at most its resident budget")
    void theResidentBudgetHolds() {
        final SnapshotGrid grid = new SnapshotGrid(factory, MIN_Y, HEIGHT);
        // one filled section per chunk, and far more chunks than the resident budget allows
        for (int chunkX = 0; chunkX < SectionSnapshotCache.MAX_CACHED_SECTIONS + 64; chunkX++) {
            grid.load(chunkX, 0);
            grid.set(chunkX * 16, MIN_Y, 0, Blocks.STONE.defaultBlockState());
        }
        final SectionSnapshotCache cache = new SectionSnapshotCache();
        for (int chunkX = 0; chunkX < SectionSnapshotCache.MAX_CACHED_SECTIONS + 64; chunkX++) {
            // one tick for all of them: nothing may expire while the budget is being filled
            assertNotNull(cache.capture(grid, chunkX, 0, chunkX, 0, 100L), "one chunk always fits");
        }
        assertEquals(SectionSnapshotCache.MAX_CACHED_SECTIONS, cache.size(), "the resident budget is a hard cap");
    }

    @Test
    @DisplayName("every section of a chunk column is copied, not only the ones near the mob")
    void theWholeColumnIsCaptured() {
        final SnapshotGrid grid = this.floor(0, 0);
        // a second floor far below the mob: the ground search walks down to the bottom of the world
        grid.set(0, MIN_Y + 1, 0, Blocks.DEEPSLATE.defaultBlockState());
        final SectionSnapshotCache cache = new SectionSnapshotCache();
        final SectionSnapshotCache.Snapshot snapshot = cache.capture(grid, 0, 0, 0, 0, 100L);
        assertNotNull(snapshot);

        assertEquals(Blocks.DEEPSLATE.defaultBlockState(), snapshot.getBlockState(0, MIN_Y + 1, 0),
            "a search reads the whole column, so the snapshot has to carry it");
    }

    @Test
    @DisplayName("the same section object is shared by two captures in one lifetime")
    void twoCapturesShareTheSameCopy() {
        final SnapshotGrid grid = this.floor(0, 0);
        final SectionSnapshotCache cache = new SectionSnapshotCache();
        final SectionSnapshotCache.Snapshot first = cache.capture(grid, 0, 0, 0, 0, 100L);
        final SectionSnapshotCache.Snapshot second = cache.capture(grid, 0, 0, 0, 0, 100L);
        assertNotNull(first);
        assertNotNull(second);

        final BlockState firstState = first.getBlockState(0, -61, 0);
        assertSame(firstState, second.getBlockState(0, -61, 0), "a shared copy answers with the same state instance");
        assertFalse(first.bytes() == 0L && second.bytes() == 0L, "a copied section has a size");
    }

    /**
     * Builds a flat stone floor at y=-61 for a chunk.
     *
     * @param chunkX chunk x
     * @param chunkZ chunk z
     * @return the grid
     */
    private SnapshotGrid floor(final int chunkX, final int chunkZ) {
        final SnapshotGrid grid = new SnapshotGrid(factory, MIN_Y, HEIGHT).load(chunkX, chunkZ);
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                grid.set(chunkX * 16 + x, -61, chunkZ * 16 + z, Blocks.STONE.defaultBlockState());
            }
        }
        return grid;
    }
}
