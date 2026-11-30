package kz.bejiihiu.tuff.async.redstone;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The one-cascade memo: what it remembers, how long it remembers it, and whether remembering changes a result.
 *
 * <p>Scoping is tested on the region state directly - open, read, write, close, open again - because that is
 * the whole lifetime the patch gives it. The cap is tested on the real {@link RedstoneCascadeMemo} through the
 * real {@link RedstoneRegionState#rememberRead}/{@link RedstoneRegionState#publishWrite} pair: a write to a
 * position that is already remembered must overwrite its entry even when the map is full, and once the map
 * freezes every read must come from the backing reader.
 *
 * <p>The parity gate runs the four circuits of {@link WireCircuit} for 400 scripted ticks twice, once without
 * the memo and once with it, and compares the full circuit state after every tick; the same run has to show
 * hits and at least a four-fold reduction in map reads, otherwise the gate would pass on a memo nobody used.
 * That is a measurement of the memo against a fake world, not of a live server.
 */
@AllFeatures
@DisplayName("redstone cascade memo")
class RedstoneCascadeMemoTest {

    private static final BlockPos FIRST = new BlockPos(2, 70, 2);
    private static final BlockPos SECOND = new BlockPos(3, 70, 2);

    @Test
    @DisplayName("a cascade reuses a read and a closed cascade remembers nothing")
    void cascadeScope() {
        final RedstoneRegionState region = new RedstoneRegionState();
        final BlockState wire = Blocks.REDSTONE_WIRE.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        assertNull(region.memo(), "no cascade, no memo");

        region.beginCascade();
        final RedstoneCascadeMemo memo = region.memo();
        assertNotNull(memo);
        assertNull(memo.get(FIRST), "first read misses");
        memo.put(FIRST, wire);
        assertSame(wire, memo.get(FIRST), "the second read is the remembered one");
        memo.put(SECOND, stone);
        assertSame(stone, memo.get(SECOND));

        final RedstoneMetrics.Snapshot beforeFirst = RedstoneMetrics.snapshot();
        region.endCascade();
        assertNull(region.memo(), "closing the cascade closes the memo");
        final RedstoneMetrics.Snapshot first = delta(beforeFirst);
        assertEquals(2L, first.memoHits());
        assertEquals(1L, first.memoMisses());

        region.beginCascade();
        assertNull(region.memo().get(FIRST), "the next cascade starts empty, nothing is carried across ticks");
        final RedstoneMetrics.Snapshot beforeSecond = RedstoneMetrics.snapshot();
        region.endCascade();
        final RedstoneMetrics.Snapshot second = delta(beforeSecond);
        assertEquals(0L, second.memoHits(), "a fresh cascade has reused nothing");
        assertEquals(1L, second.memoMisses());
    }

    @Test
    @DisplayName("a write to a saved position is visible even when the map is full")
    void writeThroughSurvivesTheCap() {
        final RedstoneRegionState region = new RedstoneRegionState();
        region.ownership = (level, pos) -> true;
        final Level level = Mockito.mock(Level.class);
        final BlockPos target = new BlockPos(0, 70, 0);
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState dirt = Blocks.DIRT.defaultBlockState();

        region.beginCascade();
        assertNull(region.readMemo(target), "first read misses");
        region.rememberRead(level, target, stone);
        assertSame(stone, region.readMemo(target));

        for (int i = 0; i < 8191; i++) {
            final BlockPos pos = new BlockPos(1 + i % 1000, 60 + i / 1000, 5);
            assertNull(region.readMemo(pos), "every position below the cap is a miss before it is saved");
            region.rememberRead(level, pos, stone);
        }

        assertSame(stone, region.readMemo(target), "the target is still remembered at the cap");
        region.publishWrite(target, dirt);
        assertSame(dirt, region.readMemo(target), "a write at the cap must overwrite the saved state");
        assertFalse(region.memo().frozen());

        final BlockPos overflow = new BlockPos(0, 100, 0);
        region.rememberRead(level, overflow, stone);
        assertTrue(region.memo().frozen(), "a new position past the cap freezes the map");
        assertNull(region.readMemo(target), "after the freeze nothing is answered from the map");
        region.publishWrite(target, dirt);
        assertNull(region.readMemo(target), "a write after the freeze cannot be answered stale from the map");
        region.endCascade();
    }

    @Test
    @DisplayName("a read of another region's chunk is never remembered")
    void foreignChunkReadsBypassTheMemo() {
        final RedstoneRegionState region = new RedstoneRegionState();
        region.ownership = (level, pos) -> pos.getX() >= 0;
        final Level level = Mockito.mock(Level.class);
        final BlockPos own = new BlockPos(4, 70, 0);
        final BlockPos foreign = new BlockPos(-4, 70, 0);

        final WireWorld world = new WireWorld(region);
        world.owner((levelAt, pos) -> pos.getX() >= 0);
        world.put(own, Blocks.REDSTONE_WIRE.defaultBlockState());
        world.put(foreign, Blocks.REDSTONE_WIRE.defaultBlockState());
        region.beginCascade();
        try {
            assertEquals(Blocks.REDSTONE_WIRE.defaultBlockState(), world.read(own));
            assertEquals(Blocks.REDSTONE_WIRE.defaultBlockState(), world.read(foreign));
            assertEquals(2L, world.chunkReads(), "both first reads go to the chunk");
            world.read(own);
            assertEquals(2L, world.chunkReads(), "the owned position is reused");
            world.read(foreign);
            assertEquals(3L, world.chunkReads(), "the foreign position is read again, never remembered");
            region.rememberRead(level, foreign, Blocks.DIRT.defaultBlockState());
            assertNull(region.readMemo(foreign), "a foreign position cannot be inserted by hand either");
        } finally {
            region.endCascade();
        }
    }

    @Test
    @DisplayName("a nested cascade shares the session and only the outer close flushes")
    void nestingIsSafe() {
        final RedstoneRegionState region = new RedstoneRegionState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        region.beginCascade();
        region.beginCascade();
        region.memo().put(FIRST, stone);
        assertSame(stone, region.readMemo(FIRST));
        region.endCascade();
        assertNotNull(region.memo(), "the outer cascade still owns the memo");
        assertSame(stone, region.readMemo(FIRST));
        region.endCascade();
        assertNull(region.memo());
        region.endCascade();
        assertNull(region.memo());
    }

    @Test
    @DisplayName("every circuit is identical with and without the memo, after every one of 400 scripted ticks")
    void wireResultsAreIdentical() {
        final long seed = 20261130L;
        for (WireCircuit.Kind kind : WireCircuit.Kind.values()) {
            final RedstoneMetrics.Snapshot before = RedstoneMetrics.snapshot();
            final WireCircuit.Run plain = WireCircuit.run(kind, seed, 400, false);
            final WireCircuit.Run memo = WireCircuit.run(kind, seed, 400, true);

            assertEquals(plain.timeline().size(), memo.timeline().size());
            for (int tick = 0; tick < plain.timeline().size(); tick++) {
                assertEquals(plain.timeline().get(tick), memo.timeline().get(tick), kind + " diverged on tick " + tick);
            }
            assertEquals(plain.maxPower(), memo.maxPower(), kind + " reached a different power");
            assertTrue(plain.maxPower() > 0, kind + " must actually carry a signal");
            assertTrue(memo.chunkReads() * 4L <= plain.chunkReads(), kind + " must read the world at least four times less with the memo");

            final RedstoneMetrics.Snapshot since = delta(before);
            System.out.println("[tuff-redstone] " + kind + ": " + since.memoHits() + " hit(s) / " + since.memoMisses()
                + " miss(es), chunk reads " + plain.chunkReads() + " -> " + memo.chunkReads()
                + ", max wire power " + memo.maxPower() + ", scripted ticks " + plain.timeline().size());
            assertTrue(since.memoHits() > 0L, kind + " must reuse reads, otherwise the parity gate is vacuous");
            assertTrue(since.memoMisses() > 0L, kind + " must still read the world on a miss");
            assertTrue(plain.timeline().stream().distinct().count() > 1L, kind + " must actually change during the run");
        }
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
