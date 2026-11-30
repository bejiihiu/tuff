package kz.bejiihiu.tuff.async.redstone;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The one-cascade memo: what it remembers, how long it remembers it, and whether remembering changes a result.
 *
 * <p>Scoping is tested on the region state directly - open, read, write, close, open again - because that is
 * the whole lifetime the patch gives it. The parity gate runs the four circuits of {@link WireCircuit} for 400
 * seeded ticks twice, once without the memo and once with it, and compares the full circuit state after every
 * tick; the same run has to show hits, otherwise the gate would pass on a memo nobody used.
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
        assertInstanceOf(RedstoneCascadeMemo.class, memo);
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
    @DisplayName("closing twice or closing what was never opened does nothing")
    void endIsIdempotent() {
        final RedstoneRegionState region = new RedstoneRegionState();
        region.endCascade();
        assertNull(region.memo());

        region.beginCascade();
        region.endCascade();
        region.endCascade();
        assertNull(region.memo());
    }

    @Test
    @DisplayName("every circuit is identical with and without the memo, after every one of 400 ticks")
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
            assertTrue(memo.chunkReads() < plain.chunkReads(), kind + " must read the world less often with the memo");

            final RedstoneMetrics.Snapshot since = delta(before);
            System.out.println("[tuff-redstone] " + kind + ": " + since.memoHits() + " hit(s) / " + since.memoMisses()
                + " miss(es), chunk reads " + plain.chunkReads() + " -> " + memo.chunkReads()
                + ", max wire power " + memo.maxPower() + ", ticks " + plain.timeline().size());
            assertTrue(since.memoHits() > 0L, kind + " must reuse reads, otherwise the parity gate is vacuous");
            assertTrue(since.memoMisses() > 0L, kind + " must still read the world on a miss");
            assertTrue(plain.timeline().stream().distinct().count() > 1L, kind + " must actually change during the run");
        }
    }

    @Test
    @DisplayName("the memo is only visible inside the cascade that opened it")
    void memoIsInvisibleOutside() {
        final RedstoneRegionState region = new RedstoneRegionState();
        assertNull(region.memo());
        region.beginCascade();
        assertNotNull(region.memo());
        region.endCascade();
        assertNull(region.memo());
        region.endCascade();
        assertNull(region.memo());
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
