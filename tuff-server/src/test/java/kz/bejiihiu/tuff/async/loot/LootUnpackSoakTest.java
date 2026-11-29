package kz.bejiihiu.tuff.async.loot;

import java.time.Duration;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.loot.LootParams;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The soak gate: ten thousand seeds, one container each, nothing lost and nothing doubled.
 *
 * <p>Same comparison as {@link LootUnpackParityTest} - the offloaded unpack against vanilla's
 * {@code fill}, serialized as NBT - but over the whole ten thousand cases, and in its own JVM: a run
 * that long wants a fork of its own, and the suite runs it as a separate class so the fast gates stay
 * fast.
 *
 * <p>The environment is built once, in {@link #startEngine}, and every case costs one fill, one
 * deferred open, one applied roll and two serializations.
 */
@AllFeatures
@Timeout(600)
class LootUnpackSoakTest {

    /**
     * Cases the soak runs. The brief asks for ten thousand seeds.
     */
    static final int CASES = 10_000;

    private static AsyncComputeScheduler scheduler;

    private static ServerLevel level;

    private static Player player;

    private static LootParams eventParams;

    @BeforeAll
    static void startEngine() {
        scheduler = LootFixture.engine("Tuff Loot Soak");
        LootUnpack.bind(scheduler);
        level = LootFixture.level(false);
        player = LootFixture.player();
        eventParams = LootFixture.params(level, player);
    }

    @AfterAll
    static void stopEngine() throws InterruptedException {
        LootUnpack.unbind();
        scheduler.shutdown(Duration.ZERO);
        assertTrue(scheduler.awaitTermination(Duration.ofSeconds(10L)), "the test engine must stop");
    }

    @Test
    void tenThousandSeedsAreByteIdenticalToVanilla() throws InterruptedException {
        long referenceItems = 0L;
        long candidateItems = 0L;
        long bytes = 0L;
        int filled = 0;
        final LootUnpackParityTest.Counter before = LootUnpackParityTest.Counter.read();
        for (int index = 0; index < CASES; index++) {
            final LootFixture.Case result = LootFixture.runCase(level, player, eventParams, LootUnpackParityTest.SEED, index);
            LootUnpackParityTest.assertCase(result);
            referenceItems += result.referenceItems();
            candidateItems += result.candidateItems();
            bytes += result.reference().length;
            if (result.referenceItems() > 0) {
                filled++;
            }
        }
        final LootUnpackParityTest.Counter after = LootUnpackParityTest.Counter.read();
        assertEquals(CASES, after.applied() - before.applied(),
            "every case must have been applied from a computed roll, not from the inline fallback");
        assertEquals(0L, after.inline() - before.inline(), "no case may fall back");
        assertEquals(0L, after.staleDropped() - before.staleDropped(), "no result may be dropped");
        assertEquals(referenceItems, candidateItems, "the two sides must hold the same number of items");
        assertTrue(filled > CASES / 2, "most cases must actually place something, got " + filled);
        System.out.println("[tuff-loot] soak: " + CASES + " cases, seed " + LootUnpackParityTest.SEED
            + ", 0 mismatches, " + bytes + " byte(s) with both sides, " + referenceItems
            + " item(s) placed by vanilla, " + candidateItems + " by the offloaded path, " + filled
            + " non empty container(s)");
    }
}
