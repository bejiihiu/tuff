package kz.bejiihiu.tuff.async.redstone;

import ca.spottedleaf.moonrise.common.util.TickThread;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import net.minecraft.world.level.redstone.NeighborUpdater;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The counters of the silent drop sites, one branch per case.
 *
 * <p>Each case drives the real {@code CollectingNeighborUpdater} branch on this thread, with the region test
 * forced: the ownership check false puts the update in the cross-region bucket, the ownership check true with
 * no loaded state puts it in the unloaded bucket, and the same circuit with a loaded state must leave both at
 * zero while the update is delivered. The comparator site is driven directly on a mocked level whose
 * {@code updateNeighbourForOutputSignal} body is the real one.
 *
 * <p>The wire walk's site calls the same {@link RedstoneMetrics#crossRegionDrop} from its skip branch; that
 * branch is not reachable without a real turbo walk, so it is covered by the counter test above the branch,
 * not by driving the whole walk.
 */
@AllFeatures
@DisplayName("redstone ownership counters")
class RedstoneOwnershipCountersTest {

    private static final BlockPos POS = new BlockPos(8, 70, -3);

    @Test
    @DisplayName("a neighbour update for another region is counted, not delivered")
    void neighbourCrossRegion() {
        final Level level = Mockito.mock(Level.class);
        final RedstoneMetrics.Snapshot before = RedstoneMetrics.snapshot();
        try (MockedStatic<TickThread> tick = Mockito.mockStatic(TickThread.class);
             MockedStatic<NeighborUpdater> updates = Mockito.mockStatic(NeighborUpdater.class)) {
            tick.when(() -> TickThread.isTickThreadFor(Mockito.same(level), Mockito.any(BlockPos.class), Mockito.eq(25))).thenReturn(false);

            new CollectingNeighborUpdater(level, 1024).neighborChanged(POS, Blocks.LEVER, null);

            updates.verifyNoMoreInteractions();
        }
        final RedstoneMetrics.Snapshot since = delta(before);
        assertEquals(1L, since.crossRegionDrops());
        assertEquals(0L, since.unloadedDrops());
    }

    @Test
    @DisplayName("a neighbour update in an unloaded chunk is counted as unloaded")
    void neighbourUnloaded() {
        final Level level = Mockito.mock(Level.class);
        final RedstoneMetrics.Snapshot before = RedstoneMetrics.snapshot();
        try (MockedStatic<TickThread> tick = Mockito.mockStatic(TickThread.class);
             MockedStatic<NeighborUpdater> updates = Mockito.mockStatic(NeighborUpdater.class)) {
            tick.when(() -> TickThread.isTickThreadFor(Mockito.same(level), Mockito.any(BlockPos.class), Mockito.eq(25))).thenReturn(true);

            new CollectingNeighborUpdater(level, 1024).neighborChanged(POS, Blocks.LEVER, null);

            updates.verifyNoMoreInteractions();
        }
        final RedstoneMetrics.Snapshot since = delta(before);
        assertEquals(0L, since.crossRegionDrops());
        assertEquals(1L, since.unloadedDrops());
    }

    @Test
    @DisplayName("a same-region circuit delivers every update and counts no drops")
    void neighbourSameRegion() {
        final Level level = Mockito.mock(Level.class);
        final BlockState stone = Blocks.STONE.defaultBlockState();
        Mockito.when(level.getBlockStateIfLoaded(Mockito.any(BlockPos.class))).thenReturn(stone);
        Mockito.when(level.enabledFeatures()).thenReturn(FeatureFlags.DEFAULT_FLAGS);
        final RedstoneMetrics.Snapshot before = RedstoneMetrics.snapshot();
        try (MockedStatic<TickThread> tick = Mockito.mockStatic(TickThread.class);
             MockedStatic<NeighborUpdater> updates = Mockito.mockStatic(NeighborUpdater.class)) {
            tick.when(() -> TickThread.isTickThreadFor(Mockito.same(level), Mockito.any(BlockPos.class), Mockito.eq(25))).thenReturn(true);

            new CollectingNeighborUpdater(level, 1024).updateNeighborsAtExceptFromFacing(POS, Blocks.LEVER, null, null);

            updates.verify(() -> NeighborUpdater.executeUpdate(
                Mockito.same(level),
                Mockito.same(stone),
                Mockito.any(BlockPos.class),
                Mockito.same(Blocks.LEVER),
                Mockito.any(),
                Mockito.eq(false),
                Mockito.any(BlockPos.class)
            ), Mockito.times(6));
        }
        final RedstoneMetrics.Snapshot since = delta(before);
        assertEquals(0L, since.crossRegionDrops());
        assertEquals(0L, since.unloadedDrops());
        assertEquals(1L, since.cascades());
        assertEquals(1L, since.updates(), "the collector counts the multi update it queued, not the six directions it expands to");
    }

    @Test
    @DisplayName("a shape update for another region is counted")
    void shapeCrossRegion() {
        final Level level = Mockito.mock(Level.class);
        final RedstoneMetrics.Snapshot before = RedstoneMetrics.snapshot();
        try (MockedStatic<TickThread> tick = Mockito.mockStatic(TickThread.class);
             MockedStatic<NeighborUpdater> updates = Mockito.mockStatic(NeighborUpdater.class)) {
            tick.when(() -> TickThread.isTickThreadFor(Mockito.same(level), Mockito.any(BlockPos.class), Mockito.eq(25))).thenReturn(false);

            new CollectingNeighborUpdater(level, 1024).shapeUpdate(Direction.UP, Blocks.STONE.defaultBlockState(), POS, POS.above(), 3, 512);

            updates.verifyNoMoreInteractions();
        }
        final RedstoneMetrics.Snapshot since = delta(before);
        assertEquals(1L, since.crossRegionDrops());
        assertEquals(0L, since.unloadedDrops());
    }

    @Test
    @DisplayName("a shape update in an unloaded chunk is counted as unloaded")
    void shapeUnloaded() {
        final Level level = Mockito.mock(Level.class);
        final RedstoneMetrics.Snapshot before = RedstoneMetrics.snapshot();
        try (MockedStatic<TickThread> tick = Mockito.mockStatic(TickThread.class);
             MockedStatic<NeighborUpdater> updates = Mockito.mockStatic(NeighborUpdater.class)) {
            tick.when(() -> TickThread.isTickThreadFor(Mockito.same(level), Mockito.any(BlockPos.class), Mockito.eq(25))).thenReturn(true);
            Mockito.when(level.getChunkIfLoaded(Mockito.any(BlockPos.class))).thenReturn(null);

            new CollectingNeighborUpdater(level, 1024).shapeUpdate(Direction.UP, Blocks.STONE.defaultBlockState(), POS, POS.above(), 3, 512);

            updates.verifyNoMoreInteractions();
        }
        final RedstoneMetrics.Snapshot since = delta(before);
        assertEquals(0L, since.crossRegionDrops());
        assertEquals(1L, since.unloadedDrops());
    }

    @Test
    @DisplayName("the comparator that is not notified is counted")
    void comparatorDrops() {
        final Level level = Mockito.mock(Level.class);
        Mockito.doCallRealMethod().when(level).updateNeighbourForOutputSignal(Mockito.any(BlockPos.class), Mockito.any());
        final RedstoneMetrics.Snapshot before = RedstoneMetrics.snapshot();
        try (MockedStatic<TickThread> tick = Mockito.mockStatic(TickThread.class)) {
            tick.when(() -> TickThread.isTickThreadFor(Mockito.same(level), Mockito.any(BlockPos.class), Mockito.eq(25))).thenReturn(false);

            level.updateNeighbourForOutputSignal(POS, Blocks.REDSTONE_BLOCK);
        }
        final RedstoneMetrics.Snapshot since = delta(before);
        assertEquals(4L, since.crossRegionDrops(), "one per horizontal direction");
        assertEquals(0L, since.unloadedDrops());
    }

    @Test
    @DisplayName("a same-region comparator is updated and counted as nothing")
    void comparatorSameRegion() {
        final Level level = Mockito.mock(Level.class);
        Mockito.when(level.hasChunkAt(Mockito.any(BlockPos.class))).thenReturn(true);
        Mockito.when(level.getBlockState(Mockito.any(BlockPos.class))).thenReturn(Blocks.AIR.defaultBlockState());
        Mockito.doCallRealMethod().when(level).updateNeighbourForOutputSignal(Mockito.any(BlockPos.class), Mockito.any());
        final RedstoneMetrics.Snapshot before = RedstoneMetrics.snapshot();
        try (MockedStatic<TickThread> tick = Mockito.mockStatic(TickThread.class)) {
            tick.when(() -> TickThread.isTickThreadFor(Mockito.same(level), Mockito.any(BlockPos.class), Mockito.eq(25))).thenReturn(true);

            level.updateNeighbourForOutputSignal(POS, Blocks.REDSTONE_BLOCK);
        }
        final RedstoneMetrics.Snapshot since = delta(before);
        assertEquals(0L, since.crossRegionDrops());
        assertEquals(0L, since.unloadedDrops());
    }

    private static RedstoneMetrics.Snapshot delta(final RedstoneMetrics.Snapshot before) {
        final RedstoneMetrics.Snapshot after = RedstoneMetrics.snapshot();
        return new RedstoneMetrics.Snapshot(
            after.cascades() - before.cascades(),
            after.updates() - before.updates(),
            after.crossRegionDrops() - before.crossRegionDrops(),
            after.unloadedDrops() - before.unloadedDrops(),
            after.physicsEventsSkipped() - before.physicsEventsSkipped(),
            after.memoHits() - before.memoHits(),
            after.memoMisses() - before.memoMisses()
        );
    }
}
