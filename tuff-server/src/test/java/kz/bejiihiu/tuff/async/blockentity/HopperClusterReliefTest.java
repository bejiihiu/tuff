package kz.bejiihiu.tuff.async.blockentity;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.time.Duration;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.threads.observe.TickOrigin;
import kz.bejiihiu.tuff.threads.relief.ReliefTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The relief wiring: the cluster planner is a real unit on the trigger, an overrun calls it and a calm
 * region does not.
 *
 * <p>The overrun is fed with controlled timestamps, so the case never waits on the wall clock. The
 * applied result is still compared against a vanilla twin over the same number of ticks, which is the
 * only thing that proves the unit does useful work rather than merely being invoked.
 */
@AllFeatures
@DisplayName("hopper cluster relief unit")
class HopperClusterReliefTest {

    private static final BlockPos SOURCE = new BlockPos(2, 7, 2);
    private static final BlockPos UPPER = new BlockPos(2, 6, 2);
    private static final BlockPos MIDDLE = new BlockPos(2, 5, 2);
    private static final BlockPos LOWER = new BlockPos(2, 4, 2);
    private static final BlockPos SINK = new BlockPos(2, 3, 2);
    private static final BlockPos SINK_FAR = new BlockPos(3, 3, 2);

    @AfterEach
    void restoreStatics() {
        HopperPark.ownership = TickThread::isTickThreadFor;
        BlockEntityClusters.ownership = HopperFarm.permissiveOwnership();
    }

    @Test
    @DisplayName("an overrun invokes the unit and its applied timeline matches the vanilla farm")
    void overrunUsesTheUnit() {
        final HopperFarm reference = chain();
        final HopperFarm clustered = chain();
        final ClusterMetrics.Snapshot metrics = ClusterMetrics.snapshot();

        final ReliefTrigger trigger = window();
        try {
            reference.tick(false);
            clustered.tickCluster();
            assertSame(reference, clustered);

            overrun(trigger);

            assertTrue(trigger.snapshot().unitIds().contains(ClusterReliefUnit.ID), "the planner is a registered unit");
            assertTrue(ClusterMetrics.snapshot().reliefWindows() > metrics.reliefWindows(), "the window used the unit");
            assertTrue(ClusterMetrics.snapshot().clustersSimulated() > metrics.clustersSimulated(), "the unit captured a plan");

            for (int tick = 2; tick <= 30; tick++) {
                reference.tick(false);
                clustered.tickCluster();
                assertSame(reference, clustered);
            }
            assertTrue(ClusterMetrics.snapshot().plansApplied() > metrics.plansApplied(), "the plan was applied");
        } finally {
            trigger.close();
        }
    }

    @Test
    @DisplayName("a calm region never invokes the unit and still matches the vanilla farm")
    void calmRegionDoesNotUseTheUnit() {
        final HopperFarm reference = chain();
        final HopperFarm clustered = chain();
        final ClusterMetrics.Snapshot metrics = ClusterMetrics.snapshot();

        final ReliefTrigger trigger = window();
        try {
            reference.tick(false);
            clustered.tickCluster();
            assertSame(reference, clustered);

            for (int tick = 0; tick < 5; tick++) {
                calm(trigger, tick);
            }

            assertEquals(metrics.reliefWindows(), ClusterMetrics.snapshot().reliefWindows(),
                "a calm feed opens no window and calls no unit");
            assertEquals(0L, ClusterMetrics.snapshot().clustersSimulated() - metrics.clustersSimulated(),
                "a calm region captures no plan");

            for (int tick = 2; tick <= 30; tick++) {
                reference.tick(false);
                clustered.tickCluster();
                assertSame(reference, clustered);
            }
            assertEquals(0L, ClusterMetrics.snapshot().plansApplied() - metrics.plansApplied(),
                "a calm region applies no timeline");
        } finally {
            trigger.close();
        }
    }

    private static void assertSame(final HopperFarm reference, final HopperFarm clustered) {
        assertEquals(reference.totalItems(), clustered.totalItems(), "item total");
        assertNull(HopperFarm.describe(reference.contents(), clustered.contents()));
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

    private static void calm(final ReliefTrigger trigger, final long tick) {
        trigger.onTick(TickOrigin.EDF, 1L, 10L + tick, 0L, 0L, 0L, 0L, 1L);
    }
}
