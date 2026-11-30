package kz.bejiihiu.tuff.async.blockentity;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.time.Duration;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.threads.observe.TickOrigin;
import kz.bejiihiu.tuff.threads.relief.ReliefTrigger;
import net.minecraft.core.Direction;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ticker hook of the cluster layer: the hopper body itself has to reach the planner.
 *
 * <p>The parity and dupe gates call {@link BlockEntityClusters#tick} themselves through the harness,
 * so removing the call from {@code HopperBlockEntity.pushItemsTick} leaves them green: vanilla then
 * ticks the hopper and the outcome still matches. This gate runs the real ticker body
 * ({@code pushItemsTick}) on a working chain and requires the cluster layer to have seen it - the
 * candidate list that discovery turns into a plan is only filled from inside that hook.
 */
@AllFeatures
@DisplayName("hopper cluster ticker wiring")
class HopperClusterWiringTest {

    @AfterEach
    void restoreStatics() {
        HopperPark.ownership = TickThread::isTickThreadFor;
        BlockEntityClusters.ownership = HopperFarm.permissiveOwnership();
    }

    @Test
    @DisplayName("the patched hopper body collects cluster candidates and the unit plans from them")
    void theTickerBodyReachesThePlanner() {
        final HopperFarm farm = chain();
        final ClusterMetrics.Snapshot before = ClusterMetrics.snapshot();

        final ReliefTrigger trigger = window();
        try {
            // the production entry point: park, then the cluster hook, then the vanilla body
            farm.tick(true);
            overrun(trigger);

            assertTrue(ClusterMetrics.snapshot().clustersSeen() > before.clustersSeen(),
                "the ticker body did not collect a cluster candidate; the hook in pushItemsTick is gone");
            assertTrue(ClusterMetrics.snapshot().clustersSimulated() > before.clustersSimulated(),
                "the collected candidates did not become a plan");
        } finally {
            trigger.close();
        }
    }

    private static HopperFarm chain() {
        final HopperFarm farm = new HopperFarm();
        farm.chest(HopperFarm.SOURCE_CHEST, 3, 1);
        farm.hopper(HopperFarm.UPPER, Direction.DOWN);
        farm.hopper(HopperFarm.MIDDLE, Direction.DOWN);
        farm.hopper(HopperFarm.LOWER, Direction.DOWN);
        farm.doubleChest(HopperFarm.SINK_CHEST, HopperFarm.SINK_CHEST_FAR, 0);
        farm.order(HopperFarm.UPPER, HopperFarm.MIDDLE, HopperFarm.LOWER);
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
