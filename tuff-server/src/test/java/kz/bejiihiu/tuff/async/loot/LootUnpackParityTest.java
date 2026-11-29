package kz.bejiihiu.tuff.async.loot;

import java.time.Duration;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The fast gate: the offloaded unpack must write exactly what vanilla's fill writes.
 *
 * <p>Every case rolls the same real vanilla table from the same seed twice. The reference runs
 * {@code LootTable.fill} on the region, the candidate opens a container - which submits the roll to a
 * real compute worker - and then reads it, which applies the result on the calling thread. The two
 * containers are compared as serialized NBT, so slot order, counts and every component take part.
 *
 * <p>This class runs a subset of the seeds the soak gate runs; {@link LootUnpackSoakTest} repeats the
 * whole ten thousand in its own JVM. The environment - the data pack, the registries, the level and
 * the parameters - is built once per class, so a case costs one fill, one rolled unpack and two
 * serializations.
 */
@AllFeatures
@Timeout(300)
class LootUnpackParityTest {

    /**
     * Seed of the gate. A failure prints the case index and its seed, so one case replays alone.
     */
    static final long SEED = 20261129L;

    /**
     * Cases this class runs. The full ten thousand run in the soak gate.
     */
    static final int CASES = 1_000;

    private static AsyncComputeScheduler scheduler;

    private static ServerLevel level;

    private static Player player;

    @BeforeAll
    static void startEngine() {
        scheduler = LootFixture.engine("Tuff Loot Parity");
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
    void aThousandSeedsAreByteIdenticalToVanilla() throws InterruptedException {
        final LootParams eventParams = LootFixture.params(level, player);
        final Counter before = Counter.read();
        for (int index = 0; index < CASES; index++) {
            assertCase(LootFixture.runCase(level, player, eventParams, SEED, index));
        }
        final Counter after = Counter.read();
        assertEquals(CASES, after.applied() - before.applied(),
            "every case must have been applied from a computed roll, not from the inline fallback");
        assertEquals(0L, after.inline() - before.inline(), "no case may fall back");
        assertEquals(0L, after.staleDropped() - before.staleDropped(), "no result may be dropped");
        System.out.println("[tuff-loot] parity: " + CASES + " cases, seed " + SEED
            + ", 0 mismatches, all applied off the region");
    }

    @Test
    void theFirstReadAfterTheOpenSeesTheItems() throws InterruptedException {
        final ResourceKey<LootTable> key = LootFixture.ROLLABLE.getFirst();
        final long lootSeed = 918273645L;
        final ChestBlockEntity reference = LootFixture.chest(level, null, 0L);
        LootFixture.table(key).fill(reference, LootFixture.params(level, player), lootSeed);
        final byte[] expected = LootFixture.content(reference);

        final ChestBlockEntity candidate = LootFixture.chest(level, key, lootSeed);
        final LootUnpackState state = LootUnpack.stateOf(candidate);
        final Counter before = Counter.read();
        candidate.unpackLootTable(player);
        assertNotNull(candidate.getLootTable(), "the open must not roll on the region");
        assertTrue(state.busy(), "the open must leave a roll in flight");

        assertTrue(state.awaitIdle(Duration.ofSeconds(10L)), "the roll must finish");
        candidate.getItem(0);
        final Counter after = Counter.read();

        assertNull(candidate.getLootTable(), "the apply must clear the table");
        assertEquals(0L, after.inline() - before.inline(), "the first read must apply, not fall back");
        assertEquals(1L, after.applied() - before.applied(), "the first read must apply the computed roll");
        assertArrayEquals(expected, LootFixture.content(candidate),
            () -> "the first read must see vanilla's content: "
                + LootFixture.describe(expected, LootFixture.content(candidate)));
        // the read that drives the apply happens on the region thread, which is this one
        assertTrue(after.regionNanos() - before.regionNanos() > 0L, "the region time must be counted");
    }

    /**
     * Regression guard for the registry the fixture reads: the loaded data pack must have the tables.
     */
    @Test
    void theFixtureRollsRealVanillaTables() {
        for (final ResourceKey<LootTable> key : LootFixture.ROLLABLE) {
            assertNotNull(LootFixture.table(key), "the data pack must have " + key.identifier());
            assertTrue(LootFixture.table(key) != LootTable.EMPTY, "the table must be loaded, not the empty one");
        }
    }

    /**
     * Checks one case.
     *
     * @param result the case to check
     */
    static void assertCase(final LootFixture.Case result) {
        assertTrue(result.deferred(), "case " + result.index() + ": the open must not roll on the region");
        assertArrayEquals(result.reference(), result.candidate(),
            () -> "case " + result.index() + " (seed " + result.lootSeed() + ", table "
                + result.key().identifier() + "): " + LootFixture.describe(result.reference(), result.candidate()));
        assertEquals(result.referenceItems(), result.candidateItems(),
            () -> "case " + result.index() + " (seed " + result.lootSeed() + ", table "
                + result.key().identifier() + ") counts " + result.candidateItems() + " item(s) against "
                + result.referenceItems());
    }

    /**
     * The counters the gates read, as deltas.
     *
     * @param applied      computed rolls applied
     * @param inline       accesses that ran the vanilla path
     * @param staleDropped rolls dropped too late
     * @param regionNanos  time the region spent snapshotting and applying
     */
    record Counter(long applied, long inline, long staleDropped, long regionNanos) {

        static Counter read() {
            final LootUnpackMetrics.Snapshot snapshot = LootUnpack.metrics().snapshot();
            long inline = 0L;
            for (final Long count : snapshot.inline().values()) {
                inline += count;
            }
            return new Counter(snapshot.applied(), inline, snapshot.staleDrops(), snapshot.regionNanos());
        }
    }
}
