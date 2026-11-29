package kz.bejiihiu.tuff.async.loot;

import java.time.Duration;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import net.kyori.adventure.text.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.storage.loot.LootTable;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.world.LootGenerateEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the loot event can do to an offloaded roll, and what the region does about it.
 *
 * <p>The event is the one place a plugin sees the loot before it is placed, and it can cancel, replace
 * the list, or rewrite a stack in place. The last one is the interesting case: the objects the plugin
 * gets are mirrors of the rolled stacks, so an in place edit rewrites the roll itself, and a comparison
 * against those same objects would see "no change" and place the plan computed before the edit.
 *
 * <p>The reference for every case is vanilla's own {@code LootTable.fill} with the same listener
 * registered, so the comparison is against what the server would have done, not against a guess.
 */
@AllFeatures
@Timeout(180)
class LootUnpackEventTest {

    private static AsyncComputeScheduler scheduler;

    private static ServerLevel level;

    @BeforeAll
    static void startEngine() {
        scheduler = LootFixture.engine("Tuff Loot Event");
        LootUnpack.bind(scheduler);
        level = LootFixture.level(false);
    }

    @AfterAll
    static void stopEngine() throws InterruptedException {
        LootUnpack.unbind();
        scheduler.shutdown(Duration.ZERO);
        assertTrue(scheduler.awaitTermination(Duration.ofSeconds(10L)), "the test engine must stop");
    }

    @Test
    void anInPlaceEditByTheEventIsPlaced() throws InterruptedException {
        final Listener listener = new InPlaceNameEdit();
        register(listener);
        try {
            final ResourceKey<LootTable> key = LootFixture.ROLLABLE.getFirst();
            final long lootSeed = 6142026L;
            final byte[] expected = vanilla(key, lootSeed, LootFixture.serverPlayer());

            final Player opener = LootFixture.serverPlayer();
            final ChestBlockEntity candidate = LootFixture.chest(level, key, lootSeed);
            final LootUnpackState state = LootUnpack.stateOf(candidate);
            final Counters before = Counters.read();
            candidate.unpackLootTable(opener);
            assertTrue(state.awaitIdle(Duration.ofSeconds(10L)), "the roll must finish");
            candidate.getItem(0);
            final Counters after = Counters.read();

            assertArrayEquals(expected, LootFixture.content(candidate),
                () -> "the edited stack must be what gets placed: "
                    + LootFixture.describe(expected, LootFixture.content(candidate)));
            assertEquals(1L, after.replayed() - before.replayed(),
                "an in place edit must be seen as a change, not compared against itself");
        } finally {
            HandlerList.unregisterAll(listener);
        }
    }

    @Test
    void aCancelledEventPlacesNothing() throws InterruptedException {
        final Listener listener = new Cancel();
        register(listener);
        try {
            final ResourceKey<LootTable> key = LootFixture.ROLLABLE.getFirst();
            final long lootSeed = 771122L;
            final Player opener = LootFixture.serverPlayer();
            final ChestBlockEntity candidate = LootFixture.chest(level, key, lootSeed);
            final LootUnpackState state = LootUnpack.stateOf(candidate);
            final Counters before = Counters.read();
            candidate.unpackLootTable(opener);
            assertTrue(state.awaitIdle(Duration.ofSeconds(10L)), "the roll must finish");
            candidate.getItem(0);
            final Counters after = Counters.read();

            assertEquals(0, LootFixture.items(candidate), "a cancelled event places nothing");
            assertTrue(candidate.getLootTable() == null, "the table must be gone, exactly like vanilla");
            assertEquals(1L, after.cancelled() - before.cancelled(), "the cancellation must be counted");
        } finally {
            HandlerList.unregisterAll(listener);
        }
    }

    @Test
    void theLootCriterionFiresOncePerContainer() throws InterruptedException {
        final ResourceKey<LootTable> key = LootFixture.ROLLABLE.get(2);
        final long lootSeed = 998877L;
        final Player opener = LootFixture.serverPlayer();
        final ChestBlockEntity candidate = LootFixture.chest(level, key, lootSeed);
        final LootUnpackState state = LootUnpack.stateOf(candidate);
        final Counters before = Counters.read();
        candidate.unpackLootTable(opener);
        assertTrue(state.awaitIdle(Duration.ofSeconds(10L)), "the roll must finish");
        candidate.getItem(0);
        // a second open finds no table: nothing may be submitted and nothing may be granted again
        candidate.unpackLootTable(opener);
        candidate.unpackLootTable(null);
        final Counters after = Counters.read();

        assertEquals(1L, after.criteria() - before.criteria(),
            "the loot criterion must fire exactly once for one unpack");
        assertEquals(0L, after.submitted() - before.submitted() - 1L,
            "a reopened container must not submit a second roll");
    }

    @Test
    void aReplenishAfterTheSubmissionLeavesTheTableToVanilla() throws InterruptedException {
        final ResourceKey<LootTable> key = LootFixture.ROLLABLE.get(3);
        final long lootSeed = 121314L;
        final Player opener = LootFixture.serverPlayer();
        final ChestBlockEntity candidate = LootFixture.chest(level, key, lootSeed);
        final LootUnpackState state = LootUnpack.stateOf(candidate);
        candidate.unpackLootTable(opener);
        assertTrue(state.awaitIdle(Duration.ofSeconds(10L)), "the roll must finish");

        final Counters before = Counters.read();
        LootFixture.autoReplenish(level, true);
        try {
            candidate.getItem(0);
            final Counters after = Counters.read();

            assertEquals(0L, after.criteria() - before.criteria(),
                "a fill this path does not own must not grant the criterion first");
            assertEquals(1L, after.staleDropped() - before.staleDropped(),
                "the roll must be dropped, since the replenish path owns the fill");
            assertNotNull(candidate.getLootTable(), "this path must not clear a table it does not own");
        } finally {
            LootFixture.autoReplenish(level, false);
        }
    }

    /**
     * Rolls one container the vanilla way, with the listeners currently registered.
     *
     * @param key      table to fill from
     * @param lootSeed seed of the roll
     * @param opener   player the event is fired for
     * @return the serialized contents vanilla would write
     */
    private static byte[] vanilla(final ResourceKey<LootTable> key, final long lootSeed, final Player opener) {
        final ChestBlockEntity reference = LootFixture.chest(level, null, 0L);
        LootFixture.table(key).fill(reference, LootFixture.params(level, opener), lootSeed);
        return LootFixture.content(reference);
    }

    private static void register(final Listener listener) {
        final Plugin plugin = Mockito.mock(Plugin.class);
        Mockito.when(plugin.isEnabled()).thenReturn(true);
        Mockito.when(plugin.getName()).thenReturn("LootUnpackEventTest");
        Bukkit.getPluginManager().registerEvents(listener, plugin);
    }

    /**
     * Rewrites the first stack through the mirror the event hands out, the way a plugin would.
     */
    private static final class InPlaceNameEdit implements Listener {

        @EventHandler
        public void onLoot(final LootGenerateEvent event) {
            final ItemStack first = event.getLoot().getFirst();
            first.editMeta(meta -> meta.displayName(Component.text("edited by a plugin")));
        }
    }

    /**
     * Drops the loot the way vanilla allows.
     */
    private static final class Cancel implements Listener {

        @EventHandler
        public void onLoot(final LootGenerateEvent event) {
            event.setCancelled(true);
        }
    }

    /**
     * The counters these cases read.
     *
     * @param submitted     rolls handed to the pool
     * @param replayed      rolls the region had to repeat
     * @param cancelled     rolls dropped because the event was cancelled
     * @param staleDropped  rolls dropped too late
     * @param criteria      loot criterion grants this path performed
     */
    private record Counters(long submitted, long replayed, long cancelled, long staleDropped, long criteria) {

        static Counters read() {
            final LootUnpackMetrics.Snapshot snapshot = LootUnpack.metrics().snapshot();
            return new Counters(
                snapshot.submitted(),
                snapshot.replayed(),
                snapshot.cancelled(),
                snapshot.staleDrops(),
                snapshot.criteria()
            );
        }
    }
}
