package kz.bejiihiu.tuff.async.blockentity;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.time.Duration;
import java.util.Map;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.threads.observe.TickOrigin;
import kz.bejiihiu.tuff.threads.relief.ReliefTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.HopperInventorySearchEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The item durability matrix: every vector that could create or destroy an item, with the same two
 * assertions - the cluster stays on the safe path and the item total is exactly what it was.
 *
 * <p>The vectors are the ones a second cluster, a player, an unloading chunk and a region border
 * produce. Each case is real: real block entities, real stacks and the real apply path. The only
 * substitution is the plan submitter, which runs synchronously so the case does not need a sleep.
 */
@AllFeatures
@DisplayName("hopper cluster durability")
class HopperClusterDupeTest {

    private static final BlockPos SOURCE = new BlockPos(2, 7, 2);
    private static final BlockPos UPPER = new BlockPos(2, 6, 2);
    private static final BlockPos MIDDLE = new BlockPos(2, 5, 2);
    private static final BlockPos LOWER = new BlockPos(2, 4, 2);
    private static final BlockPos SINK = new BlockPos(2, 3, 2);
    private static final BlockPos SINK_FAR = new BlockPos(3, 3, 2);

    private static final BlockPos SHARED_CHEST = new BlockPos(4, 6, 4);
    private static final BlockPos SHARED_CHEST_FAR = new BlockPos(5, 6, 4);
    private static final BlockPos LEFT_HOPPER = new BlockPos(4, 5, 4);
    private static final BlockPos RIGHT_HOPPER = new BlockPos(5, 5, 4);
    private static final BlockPos LEFT_SINK = new BlockPos(4, 4, 4);
    private static final BlockPos RIGHT_SINK = new BlockPos(5, 4, 4);

    @AfterEach
    void restoreStatics() {
        HopperPark.ownership = TickThread::isTickThreadFor;
        BlockEntityClusters.ownership = HopperFarm.permissiveOwnership();
    }

    @Test
    @DisplayName("two hoppers draining one chest share a cluster and never duplicate an item")
    void twoHoppersOneChest() {
        final HopperFarm reference = sharedChest();
        final HopperFarm clustered = sharedChest();
        final int before = reference.totalItems();
        final int clusteredBefore = clustered.totalItems();

        final ReliefTrigger trigger = window();
        try {
            reference.tick(false);
            clustered.tickCluster();
            assertSame(reference, clustered);
            overrun(trigger);
            for (int tick = 2; tick <= 60; tick++) {
                reference.tick(false);
                clustered.tickCluster();
                assertSame(reference, clustered);
            }
        } finally {
            trigger.close();
        }
        assertEquals(before, reference.totalItems());
        assertEquals(clusteredBefore, clustered.totalItems());
    }

    @Test
    @DisplayName("a player insert between the snapshot and the apply keeps the item")
    void playerInsertMidFlight() {
        final HopperFarm farm = chain();
        farm.tickCluster();
        final int before = farm.totalItems();
        final ClusterMetrics.Snapshot metrics = ClusterMetrics.snapshot();

        final ReliefTrigger trigger = window();
        try {
            overrun(trigger);
            farm.containerAt(SINK).setItem(0, new ItemStack(Items.DIAMOND, 1));
            farm.containerAt(SINK).setChanged();

            farm.tickCluster();

            assertTrue(ClusterMetrics.snapshot().refusals().getOrDefault(ClusterRefusal.MISMATCH, 0L)
                > metrics.refusals().getOrDefault(ClusterRefusal.MISMATCH, 0L), "the changed slot invalidates the plan");
            assertEquals(before + 1, farm.totalItems(), "the inserted diamond is still there and nothing else moved away");
        } finally {
            trigger.close();
        }
    }

    @Test
    @DisplayName("a member that disappears mid-flight drops the timeline and loses nothing")
    void unloadMidFlight() {
        final HopperFarm farm = chain();
        farm.tickCluster();
        final int before = farm.totalItems();
        final ClusterMetrics.Snapshot metrics = ClusterMetrics.snapshot();

        final ReliefTrigger trigger = window();
        try {
            overrun(trigger);
            farm.hopperAt(MIDDLE).setRemoved();

            farm.tickCluster();

            assertTrue(ClusterMetrics.snapshot().refusals().getOrDefault(ClusterRefusal.UNLOAD, 0L)
                > metrics.refusals().getOrDefault(ClusterRefusal.UNLOAD, 0L), "the missing member is noticed");
            assertEquals(before, farm.totalItems(), "the removed hopper kept its items and nobody duplicated them");
        } finally {
            trigger.close();
        }
    }

    @Test
    @DisplayName("a container search listener keeps the cluster inline")
    void pluginListenerInline() {
        final HopperFarm farm = chain();
        farm.tickCluster();
        final ClusterMetrics.Snapshot metrics = ClusterMetrics.snapshot();

        final HandlerList handlers = HopperInventorySearchEvent.getHandlerList();
        final RegisteredListener listener = new RegisteredListener(
            Mockito.mock(Listener.class), (registered, event) -> { }, EventPriority.NORMAL, Mockito.mock(Plugin.class), false
        );
        final ReliefTrigger trigger = window();
        handlers.register(listener);
        try {
            overrun(trigger);
        } finally {
            handlers.unregister(listener);
            trigger.close();
        }

        assertTrue(ClusterMetrics.snapshot().refusals().getOrDefault(ClusterRefusal.PLUGIN, 0L)
            > metrics.refusals().getOrDefault(ClusterRefusal.PLUGIN, 0L), "the listener is a refusal");
        assertEquals(0L, ClusterMetrics.snapshot().clustersSimulated() - metrics.clustersSimulated(),
            "no plan is submitted while a plugin can rewrite the transfer");
    }

    @Test
    @DisplayName("a loot table on a container keeps the cluster inline and is not unpacked")
    void lootTableInline() {
        final HopperFarm farm = chain();
        farm.tickCluster();
        ((ChestBlockEntity) farm.containerAt(SINK)).setLootTable(
            ResourceKey.create(Registries.LOOT_TABLE, Identifier.parse("minecraft:chests/simple_dungeon")), 4242L
        );
        final ClusterMetrics.Snapshot metrics = ClusterMetrics.snapshot();

        final ReliefTrigger trigger = window();
        try {
            overrun(trigger);
        } finally {
            trigger.close();
        }

        assertTrue(ClusterMetrics.snapshot().refusals().getOrDefault(ClusterRefusal.LOOT, 0L)
            > metrics.refusals().getOrDefault(ClusterRefusal.LOOT, 0L), "the table is a refusal");
        assertEquals(0L, ClusterMetrics.snapshot().clustersSimulated() - metrics.clustersSimulated(),
            "no plan touches a container whose state would unpack a table");
    }

    private static void assertSame(final HopperFarm reference, final HopperFarm clustered) {
        final Map<BlockPos, byte[]> expected = reference.contents();
        final Map<BlockPos, byte[]> actual = clustered.contents();
        assertNull(HopperFarm.describe(expected, actual), HopperFarm.describe(expected, actual));
        assertEquals(reference.totalItems(), clustered.totalItems(), "the two farms hold the same item total");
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

    private static HopperFarm sharedChest() {
        final HopperFarm farm = new HopperFarm();
        final ChestBlockEntity near = farm.doubleChest(SHARED_CHEST, SHARED_CHEST_FAR, 0);
        near.setItem(0, new ItemStack(Items.COBBLESTONE, 2));
        near.setItem(1, new ItemStack(Items.COBBLESTONE, 2));
        ((ChestBlockEntity) farm.containerAt(SHARED_CHEST_FAR)).setItem(0, new ItemStack(Items.COBBLESTONE, 2));
        farm.hopper(LEFT_HOPPER, Direction.DOWN);
        farm.hopper(RIGHT_HOPPER, Direction.DOWN);
        farm.chest(LEFT_SINK, 0, 27);
        farm.chest(RIGHT_SINK, 0, 27);
        farm.order(LEFT_HOPPER, RIGHT_HOPPER);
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
