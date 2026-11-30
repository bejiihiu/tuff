package kz.bejiihiu.tuff.async.blockentity;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.threads.observe.TickOrigin;
import kz.bejiihiu.tuff.threads.relief.ReliefTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The gate of the cluster: a deterministic farm, ticked twice, once vanilla and once behind an ordered
 * timeline, compared at every horizon boundary.
 *
 * <p>The two runs take the same number of ticks. A relief window is opened after the first tick, so
 * the plan covers ticks two onwards; with the test's synchronous submitter the result is available
 * before the next tick, which removes the one-to-three tick latency production has. The gate still
 * compares at horizon boundaries, because production cannot promise more than that: the farm is
 * frozen while the worker runs, so a per-tick wall-clock parity is not achievable with an asynchronous
 * pool. The bytes compared are the serialized slots of every container, exactly what a player, a
 * comparator or another hopper would see.
 */
@AllFeatures
@DisplayName("hopper cluster parity")
class HopperClusterParityTest {

    private static final BlockPos SOURCE = new BlockPos(2, 7, 2);
    private static final BlockPos UPPER = new BlockPos(2, 6, 2);
    private static final BlockPos MIDDLE = new BlockPos(2, 5, 2);
    private static final BlockPos LOWER = new BlockPos(2, 4, 2);
    private static final BlockPos SINK = new BlockPos(2, 3, 2);
    private static final BlockPos SINK_FAR = new BlockPos(3, 3, 2);

    private static final BlockPos LOOP_A = new BlockPos(8, 4, 8);
    private static final BlockPos LOOP_B = new BlockPos(9, 4, 8);

    private static final BlockPos DRAIN_SOURCE = new BlockPos(12, 7, 12);
    private static final BlockPos DRAIN_HOPPER = new BlockPos(12, 6, 12);
    private static final BlockPos DRAIN_SINK = new BlockPos(12, 5, 12);

    @AfterEach
    void restoreStatics() {
        HopperPark.ownership = TickThread::isTickThreadFor;
        BlockEntityClusters.ownership = HopperFarm.permissiveOwnership();
    }

    @Test
    @DisplayName("a draining chain ends every horizon where the vanilla chain ends")
    void chainHorizonParity() {
        final HopperFarm reference = chain();
        final HopperFarm clustered = chain();
        runParity(reference, clustered, 60);
    }

    @Test
    @DisplayName("two hoppers pushing into each other keep the same slots as vanilla")
    void loopHorizonParity() {
        final HopperFarm reference = loop();
        final HopperFarm clustered = loop();
        runParity(reference, clustered, 40);
    }

    @Test
    @DisplayName("a hopper draining its source into a sink keeps the same slots as vanilla")
    void drainHorizonParity() {
        final HopperFarm reference = drain();
        final HopperFarm clustered = drain();
        runParity(reference, clustered, 40);
    }

    @Test
    @DisplayName("a cluster that straddles the region cube stays vanilla and never duplicates an item")
    void borderClusterStaysInline() {
        final HopperFarm farm = chain();
        farm.ownership((level, pos) -> !pos.equals(SINK), false);
        farm.tickCluster();
        final int before = farm.totalItems();
        final ClusterMetrics.Snapshot metrics = ClusterMetrics.snapshot();

        final ReliefTrigger trigger = window();
        try {
            overrun(trigger);
        } finally {
            trigger.close();
        }

        assertTrue(ClusterMetrics.snapshot().refusals().getOrDefault(ClusterRefusal.FOREIGN, 0L)
            > metrics.refusals().getOrDefault(ClusterRefusal.FOREIGN, 0L), "the cube check refuses the cluster");
        assertEquals(before, farm.totalItems(), "nothing was created or destroyed by the refusal");
        assertEquals(0L, ClusterMetrics.snapshot().clustersSimulated() - metrics.clustersSimulated(),
            "a refused cluster never submits a plan");
    }

    private static void runParity(final HopperFarm reference, final HopperFarm clustered, final int ticks) {
        final ReliefTrigger trigger = window();
        final int itemsBefore = reference.totalItems();
        final int clusteredBefore = clustered.totalItems();
        final ClusterMetrics.Snapshot before = ClusterMetrics.snapshot();
        int bytes = 0;
        try {
            reference.tick(false);
            clustered.tickCluster();
            bytes += assertSame(reference, clustered, 1);

            overrun(trigger);
            for (int tick = 2; tick <= ticks; tick++) {
                reference.tick(false);
                clustered.tickCluster();
                bytes += assertSame(reference, clustered, tick);
            }
        } finally {
            trigger.close();
        }
        assertEquals(itemsBefore, reference.totalItems(), "the reference farm conserved its items");
        assertEquals(clusteredBefore, clustered.totalItems(), "the clustered farm conserved its items");
        final ClusterMetrics.Snapshot metrics = ClusterMetrics.snapshot();
        final long applied = metrics.plansApplied() - before.plansApplied();
        final long entries = metrics.logEntries() - before.logEntries();
        final long saved = metrics.ticksSaved() - before.ticksSaved();
        assertTrue(applied > 0L, "the gate must have applied at least one plan offset");
        assertTrue(saved > 0L, "the gate must have skipped at least one member tick");
        System.out.println(String.format(
            Locale.ROOT,
            "[tuff-be] cluster parity: %d ticks, 0 mismatches, %d byte(s), %d item(s), %d plan tick(s) / %d log entrie(s), %d member tick(s) saved",
            ticks,
            bytes,
            clustered.totalItems(),
            applied,
            entries,
            saved
        ));
    }

    private static int assertSame(final HopperFarm reference, final HopperFarm clustered, final int tick) {
        final Map<BlockPos, byte[]> expected = reference.contents();
        final Map<BlockPos, byte[]> actual = clustered.contents();
        final String difference = HopperFarm.describe(expected, actual);
        assertNull(difference, "tick " + tick + ": " + difference);
        assertEquals(reference.totalItems(), clustered.totalItems(), "item total at tick " + tick);
        int bytes = 0;
        for (final byte[] value : expected.values()) {
            bytes += value.length;
        }
        return bytes;
    }

    private static HopperFarm chain() {
        final HopperFarm farm = new HopperFarm();
        farm.chest(SOURCE, 3, 1);
        farm.hopper(UPPER, Direction.DOWN);
        farm.hopper(MIDDLE, Direction.DOWN);
        farm.hopper(LOWER, Direction.DOWN);
        farm.doubleChest(SINK, SINK_FAR, 0);
        farm.order(UPPER, MIDDLE, LOWER);
        return farm;
    }

    private static HopperFarm loop() {
        final HopperFarm farm = new HopperFarm();
        farm.hopper(LOOP_A, Direction.EAST);
        farm.hopper(LOOP_B, Direction.WEST);
        farm.block(LOOP_A.above(), Blocks.STONE.defaultBlockState());
        farm.block(LOOP_B.above(), Blocks.STONE.defaultBlockState());
        farm.fill(farm.hopperAt(LOOP_A), 3);
        farm.fill(farm.hopperAt(LOOP_B), 3);
        farm.order(LOOP_A, LOOP_B);
        return farm;
    }

    private static HopperFarm drain() {
        final HopperFarm farm = new HopperFarm();
        farm.chest(DRAIN_SOURCE, 2, 1);
        farm.hopper(DRAIN_HOPPER, Direction.DOWN);
        farm.chest(DRAIN_SINK, 0, 27);
        farm.order(DRAIN_HOPPER);
        return farm;
    }

    private static ReliefTrigger window() {
        final ReliefTrigger trigger = new ReliefTrigger(new RegionReliefSettings.Trigger(
            Duration.ofNanos(1L),
            1,
            1,
            Duration.ZERO,
            64,
            Duration.ofHours(1L),
            Duration.ofHours(1L)
        ));
        assertTrue(trigger.register(BlockEntityClusters.reliefUnit()));
        return trigger;
    }

    private static void overrun(final ReliefTrigger trigger) {
        trigger.onTick(TickOrigin.EDF, 1L, 1L, 0L, 0L, 10L, 0L, 1L);
    }
}
