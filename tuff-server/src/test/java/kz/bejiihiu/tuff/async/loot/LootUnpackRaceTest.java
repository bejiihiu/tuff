package kz.bejiihiu.tuff.async.loot;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ComputeTask;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.internal.engine.impl.ComputeSchedulers;
import kz.bejiihiu.tuff.compute.internal.util.ComputeClock;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.storage.loot.LootTable;
import org.bukkit.support.environment.AllFeatures;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The races: two opens of the same container, a hopper in the same tick, a reopen, a reload in the
 * middle, and a table that cannot leave the region.
 *
 * <p>The interesting window is the one between the submission and the next access. Each test opens it
 * deliberately - either by parking the only virtual permit, so the roll cannot start, or by swapping
 * the registry the apply reads - and then checks that exactly one roll reached the container and that
 * the counters say so.
 */
@AllFeatures
@Timeout(300)
class LootUnpackRaceTest {

    private static AsyncComputeScheduler scheduler;

    private static ServerLevel level;

    private static Player player;

    @BeforeAll
    static void startEngine() {
        // one worker and one virtual permit: a parked task really stops the roll, which is what turns
        // "the roll has not landed yet" into a state of the world instead of a race
        scheduler = engine(1, 1);
        LootUnpack.bind(scheduler);
        level = LootFixture.level(false);
        player = LootFixture.player();
    }

    @AfterAll
    static void stopEngine() throws InterruptedException {
        LootUnpack.unbind();
        scheduler.shutdown(Duration.ZERO);
        assertTrue(scheduler.awaitTermination(Duration.ofSeconds(10L)), "the test engine must stop");
    }

    @Test
    void twoOpensInTheSameTickRollExactlyOnce() throws InterruptedException {
        final ResourceKey<LootTable> key = LootFixture.ROLLABLE.get(1);
        final long lootSeed = 553311L;
        final byte[] expected = vanilla(key, lootSeed);

        final ChestBlockEntity chest = LootFixture.chest(level, key, lootSeed);
        final LootUnpackState state = LootUnpack.stateOf(chest);
        final Counters before = Counters.read();
        final CountDownLatch release = new CountDownLatch(1);
        park(scheduler, release);
        try {
            // first open: the roll is submitted and queued behind the parked task
            chest.unpackLootTable(player);
            assertNotNull(chest.getLootTable(), "the first open must not roll on the region");
            assertTrue(state.busy(), "the first open must leave a roll in flight");

            // second open of the same container, in the same tick: it cannot wait, so it unpacks now
            chest.unpackLootTable(player);
            assertNull(chest.getLootTable(), "the second open must have unpacked inline");
        } finally {
            release.countDown();
        }
        assertTrue(state.awaitIdle(Duration.ofSeconds(10L)), "the parked roll must finish");
        final Counters after = Counters.read();

        assertEquals(1L, after.staleDropped() - before.staleDropped(),
            "the roll of the first open must be dropped, once");
        assertEquals(1L, after.inline(LootUnpackMetrics.Reason.IN_FLIGHT) - before.inline(LootUnpackMetrics.Reason.IN_FLIGHT),
            "the second open must be counted as an in flight fallback");
        assertArrayEquals(expected, LootFixture.content(chest),
            () -> "the container must hold one roll: " + LootFixture.describe(expected, LootFixture.content(chest)));
    }

    @Test
    void aHopperInTheSameTickSeesTheContentsInline() throws InterruptedException {
        final ResourceKey<LootTable> key = LootFixture.ROLLABLE.get(2);
        final long lootSeed = 771122L;
        final byte[] expected = vanilla(key, lootSeed);

        final ChestBlockEntity chest = LootFixture.chest(level, key, lootSeed);
        final LootUnpackState state = LootUnpack.stateOf(chest);
        final Counters before = Counters.read();
        final CountDownLatch release = new CountDownLatch(1);
        park(scheduler, release);
        try {
            chest.unpackLootTable(player);
            // what a hopper does first: it asks whether there is anything to pull
            assertFalse(chest.isEmpty(), "a read in the window must not see an empty container");
            assertNull(chest.getLootTable(), "the read must have unpacked inline");
        } finally {
            release.countDown();
        }
        assertTrue(state.awaitIdle(Duration.ofSeconds(10L)), "the parked roll must finish");
        final Counters after = Counters.read();

        assertEquals(1L, after.inline(LootUnpackMetrics.Reason.IN_FLIGHT) - before.inline(LootUnpackMetrics.Reason.IN_FLIGHT),
            "the hopper read must be counted as an in flight fallback");
        assertEquals(1L, after.staleDropped() - before.staleDropped(), "the late roll must be dropped once");
        assertArrayEquals(expected, LootFixture.content(chest),
            () -> "the hopper must see one roll: " + LootFixture.describe(expected, LootFixture.content(chest)));
    }

    @Test
    void aReadThatArrivesBeforeTheRollAppliesItInline() throws InterruptedException {
        // the parked lane makes "the roll has not landed yet" a state of the world, not a race
        final CountDownLatch release = new CountDownLatch(1);
        park(scheduler, release);
        try {
            final ResourceKey<LootTable> key = LootFixture.ROLLABLE.get(5);
            final long lootSeed = 202411L;
            final byte[] expected = vanilla(key, lootSeed);
            final ChestBlockEntity chest = LootFixture.chest(level, key, lootSeed);
            final LootUnpackState state = LootUnpack.stateOf(chest);
            chest.unpackLootTable(player);
            assertTrue(state.busy(), "the roll must still be in flight");
            assertNotNull(chest.getLootTable(), "nothing is unpacked while the roll is in flight");
            // this is why the open does not wait: behind a lane that cannot answer, a waiter has no
            // bound at all, while a read has the answer immediately
            assertFalse(state.awaitIdle(Duration.ofMillis(200L)),
                "a roll behind a parked lane cannot complete, so waiting has no bound");
            assertFalse(chest.isEmpty(), "the read must unpack inline");
            assertNull(chest.getLootTable(), "the inline read must clear the table");
            assertArrayEquals(expected, LootFixture.content(chest),
                () -> "the inline read must see vanilla's content: "
                    + LootFixture.describe(expected, LootFixture.content(chest)));
        } finally {
            release.countDown();
        }
    }

    @Test
    void reopeningAnAlreadyUnpackedContainerChangesNothing() throws InterruptedException {
        final ResourceKey<LootTable> key = LootFixture.ROLLABLE.get(3);
        final long lootSeed = 993344L;
        final byte[] expected = vanilla(key, lootSeed);

        final ChestBlockEntity chest = LootFixture.chest(level, key, lootSeed);
        final LootUnpackState state = LootUnpack.stateOf(chest);
        chest.unpackLootTable(player);
        assertTrue(state.awaitIdle(Duration.ofSeconds(10L)), "the roll must finish");
        chest.getItem(0);
        final byte[] first = LootFixture.content(chest);
        final Counters before = Counters.read();

        chest.unpackLootTable(player);
        chest.unpackLootTable(player);
        final Counters after = Counters.read();

        assertArrayEquals(expected, first, "the first unpack must be vanilla's");
        assertArrayEquals(first, LootFixture.content(chest), "a reopen must not touch the contents");
        assertEquals(0L, after.submitted() - before.submitted(), "a reopen must not submit a roll");
        assertEquals(0L, after.inlineSum() - before.inlineSum(), "a reopen must not fall back either");
    }

    @Test
    void aReloadBetweenSubmitAndApplyIsCaughtByTheTableIdentity() throws InterruptedException {
        final ResourceKey<LootTable> key = LootFixture.ROLLABLE.get(4);
        final long lootSeed = 445566L;
        final byte[] expected = vanilla(key, lootSeed);
        final LootTable original = LootFixture.table(key);
        final LootTable reloaded = copyOf(original);
        assertNotSame(original, reloaded, "a reload must produce a new table instance");

        final ServerLevel reloadedLevel = LootFixture.level(false);
        final ReloadableServerRegistries.Holder swapped = Mockito.mock(ReloadableServerRegistries.Holder.class);
        Mockito.when(swapped.lookup()).thenReturn(LootFixture.loot().lookup());
        Mockito.when(swapped.getLootTable(key)).thenReturn(reloaded);
        final AtomicReference<ReloadableServerRegistries.Holder> current =
            new AtomicReference<>(LootFixture.loot());
        Mockito.when(LootFixture.server(reloadedLevel).reloadableRegistries())
            .thenAnswer(_ -> current.get());

        final ChestBlockEntity chest = LootFixture.chest(reloadedLevel, key, lootSeed);
        final LootUnpackState state = LootUnpack.stateOf(chest);
        final Counters before = Counters.read();
        chest.unpackLootTable(player);
        assertTrue(state.awaitIdle(Duration.ofSeconds(10L)), "the roll must finish before the reload");
        // the reload lands while the finished roll waits for the next access
        current.set(swapped);
        chest.getItem(0);
        final Counters after = Counters.read();

        assertNull(chest.getLootTable(), "the container must end up unpacked");
        assertEquals(1L, after.staleDropped() - before.staleDropped(),
            "a roll computed against the old registries must be dropped");
        assertEquals(1L, after.staleFallbacks() - before.staleFallbacks(),
            "the drop must be visible as a stale fallback");
        assertArrayEquals(expected, LootFixture.content(chest),
            () -> "the reloaded table must roll what vanilla rolls: "
                + LootFixture.describe(expected, LootFixture.content(chest)));
    }

    @Test
    void aTableThatNeedsTheWorldGoesInlineAndTheMetricsSaySo() {
        final ChestBlockEntity chest = LootFixture.chest(level, LootFixture.CONTEXT_TABLE, 12345L);
        final LootUnpackMetrics.Reason verdict = LootTableScan.refusal(LootFixture.table(LootFixture.CONTEXT_TABLE), LootFixture.loot().lookup());
        assertEquals(LootUnpackMetrics.Reason.CONTEXT, verdict,
            "the scan must know that this table searches the world for a structure");
        final long before = Counters.read().inline(LootUnpackMetrics.Reason.CONTEXT);
        assertFalse(LootUnpack.tryUnpack(chest, player, false),
            "a table that searches the world must unpack on the region");
        final long after = Counters.read().inline(LootUnpackMetrics.Reason.CONTEXT);
        assertEquals(before + 1L, after, "the refusal must be counted, not silent");
        assertNotNull(chest.getLootTable(), "nothing may be rolled behind the fallback's back");
    }

    @Test
    void everyVanillaChestTableIsClassified() {
        final List<String> rollable = new ArrayList<>();
        final List<String> refused = new ArrayList<>();
        for (final ResourceKey<LootTable> key : LootFixture.chestTables()) {
            final LootUnpackMetrics.@Nullable Reason reason = LootTableScan.refusal(LootFixture.table(key), LootFixture.loot().lookup());
            if (reason == null) {
                rollable.add(key.identifier().getPath());
            } else {
                refused.add(key.identifier().getPath() + " (" + reason.label() + ")");
            }
        }
        System.out.println("[tuff-loot] tables that roll on a worker (" + rollable.size() + "): "
            + String.join(", ", rollable));
        System.out.println("[tuff-loot] tables that stay inline (" + refused.size() + "): "
            + String.join(", ", refused));
        for (final ResourceKey<LootTable> key : LootFixture.ROLLABLE) {
            assertNull(LootTableScan.refusal(LootFixture.table(key), LootFixture.loot().lookup()),
                key.identifier() + " must be rollable off the region");
        }
        assertFalse(rollable.isEmpty(), "the vanilla data pack must have rollable chest tables");
        assertFalse(refused.isEmpty(), "the classification must refuse the world dependent tables");
    }

    private static byte[] vanilla(final ResourceKey<LootTable> key, final long lootSeed) {
        final ChestBlockEntity reference = LootFixture.chest(level, null, 0L);
        LootFixture.table(key).fill(reference, LootFixture.params(level, player), lootSeed);
        return LootFixture.content(reference);
    }

    private static LootTable copyOf(final LootTable table) {
        final RegistryOps<Tag> ops = RegistryOps.create(NbtOps.INSTANCE, LootFixture.loot().lookup());
        return LootTable.DIRECT_CODEC.parse(ops, LootTable.DIRECT_CODEC.encodeStart(ops, table).getOrThrow()).getOrThrow();
    }

    /**
     * Parks the only virtual permit, so a submitted roll cannot start.
     *
     * @param engine  engine that runs the roll
     * @param release latch the parked task waits on
     */
    private static void park(final AsyncComputeScheduler engine, final CountDownLatch release) {
        engine.submit(
            AsyncComputeScheduler.DEFAULT_CONSUMER_ID,
            ComputeTaskType.CUSTOM,
            ComputePriority.LOW,
            (ComputeTask<Void>) () -> {
                try {
                    if (!release.await(30L, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("the test never released the parked task");
                    }
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }
        );
    }

    @Test
    void aFailingRollFallsBackInlineAndLeavesTheContainerUntouched() throws InterruptedException {
        // the level answers the splitter once, then throws: the roll dies on the worker, not on the region
        final ServerLevel failing = LootFixture.levelThatFailsOnce();
        final ResourceKey<LootTable> key = LootFixture.ROLLABLE.get(6);
        final long lootSeed = 515253L;
        final ChestBlockEntity chest = LootFixture.chest(failing, key, lootSeed);
        final LootUnpackState state = LootUnpack.stateOf(chest);
        final Counters before = Counters.read();
        chest.unpackLootTable(player);
        assertTrue(state.awaitIdle(Duration.ofSeconds(10L)), "the failed roll must settle");
        assertEquals(1L, Counters.read().failed() - before.failed(), "the failure must be counted");

        // nothing of the worker's work touched the container, so the next open rolls it inline: the
        // reason is the failed roll, not the missing player, which is why the access has to be an open
        assertNotNull(chest.getLootTable(), "a failed roll must not clear the table");
        chest.unpackLootTable(player);
        assertNull(chest.getLootTable(), "the inline open must clear the table");
        assertTrue(LootFixture.items(chest) > 0, "the inline open must place the loot");
        assertEquals(1L, Counters.read().inline(LootUnpackMetrics.Reason.FAILED) - before.inline(LootUnpackMetrics.Reason.FAILED),
            "the fallback must be counted as a failed roll");
    }

    @Test
    void aFailureIsForgottenWhenTheTableInstanceChanges() {
        final LootUnpackState state = new LootUnpackState();
        final LootTable table = LootFixture.table(LootFixture.ROLLABLE.get(4));
        final LootTable reloaded = copyOf(table);

        state.expect(table, null);
        state.publish(null, new IllegalStateException("the body threw"));
        assertTrue(state.failedFor(table), "the same table must not be tried again");
        assertFalse(state.failedFor(reloaded), "a reloaded table gets a fresh chance");
        assertFalse(state.failedFor(reloaded), "and the failure is forgotten, not re-checked");
    }

    private static AsyncComputeScheduler engine(final int workers, final int permits) {
        final ComputeSettings defaults = ComputeSettings.defaults();
        final ComputeSettings settings = new ComputeSettings(
            new ComputeSettings.Workers(workers, 1, workers, Duration.ofSeconds(5L), "Tuff Loot Race"),
            new ComputeSettings.QueueSettings(4096, defaults.queue().overflowPolicy()),
            defaults.scheduling(),
            new ComputeSettings.Consumers(ConsumerPolicy.defaults(), Map.of(), true),
            defaults.metrics(),
            defaults.adaptive(),
            new ComputeSettings.Lanes(new ComputeSettings.Lanes.Virtual(permits, Duration.ZERO, 0)),
            Duration.ofSeconds(1L)
        );
        final AsyncComputeScheduler engine = ComputeSchedulers.create(settings, ComputeClock.system(), workers);
        engine.start();
        return engine;
    }

    /**
     * The counters this class reads.
     *
     * @param submitted      rolls handed to the pool
     * @param applied        computed rolls applied
     * @param inline         vanilla path accesses, by reason
     * @param staleDropped   rolls dropped too late
     * @param staleFallbacks drops that forced the access to roll inline
     * @param failed         rolls the pool could not compute
     */
    private record Counters(
        long submitted,
        long applied,
        Map<LootUnpackMetrics.Reason, Long> inline,
        long staleDropped,
        long staleFallbacks,
        long failed
    ) {

        static Counters read() {
            final LootUnpackMetrics.Snapshot snapshot = LootUnpack.metrics().snapshot();
            return new Counters(
                snapshot.submitted(),
                snapshot.applied(),
                snapshot.inline(),
                snapshot.staleDrops(),
                snapshot.staleFallbacks(),
                snapshot.failed()
            );
        }

        long inline(final LootUnpackMetrics.Reason reason) {
            return this.inline.getOrDefault(reason, 0L);
        }

        long inlineSum() {
            long total = 0L;
            for (final Long count : this.inline.values()) {
                total += count;
            }
            return total;
        }
    }
}

