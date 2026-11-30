package kz.bejiihiu.tuff.async.container;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.internal.engine.impl.ComputeSchedulers;
import kz.bejiihiu.tuff.compute.internal.util.ComputeClock;
import kz.bejiihiu.tuff.parity.ByteDiff;
import kz.bejiihiu.tuff.parity.ByteStream;
import net.minecraft.world.inventory.RemoteSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pipeline over a whole sequence of broadcasts, not over one diff.
 *
 * <p>A single change cannot tell a correct pipeline from one that sends the applied packet again on the
 * next broadcast: both produce the same packets in the broadcasts a short test looks at, and the extra
 * send only appears one broadcast later. The parity gate says the same thing with ten thousand cases;
 * this class says it with one readable scenario that fails by a count, so a regression has nowhere to
 * hide.
 *
 * <p>The reference is vanilla's own loop, called directly, on a menu that starts in the same state and
 * moves the same slots at the same tick.
 */
@AllFeatures
@Timeout(300)
class ContainerSlotSyncSequenceTest {

    /**
     * Broadcasts the scenario runs. Well past the second broadcast, where the one broadcast delay stops
     * being the only thing the streams differ by.
     */
    private static final int TICKS = 24;

    /**
     * Slots of the menu: a double chest, the case with the most slots per menu in production.
     */
    private static final int SLOTS = 54;

    /**
     * Slots that move per tick. Two, on consecutive slots, so most ticks have more than one packet and
     * no slot ever moves twice in the sequence.
     */
    private static final int PER_TICK = 2;

    private static final int WORKERS = 2;

    private static AsyncComputeScheduler scheduler;

    private static ContainerSetSlotEncoder encoder;

    @BeforeAll
    static void startEngine() {
        final ComputeSettings defaults = ComputeSettings.defaults();
        final ComputeSettings settings = new ComputeSettings(
            new ComputeSettings.Workers(WORKERS, 1, WORKERS, Duration.ofSeconds(5L), "Tuff Container Sequence"),
            new ComputeSettings.QueueSettings(4096, defaults.queue().overflowPolicy()),
            defaults.scheduling(),
            new ComputeSettings.Consumers(ConsumerPolicy.defaults(), Map.of(), true),
            defaults.metrics(),
            defaults.adaptive(),
            ComputeSettings.Lanes.defaults(),
            Duration.ofSeconds(1L)
        );
        scheduler = ComputeSchedulers.create(settings, ComputeClock.system(), WORKERS);
        scheduler.start();
        encoder = new ContainerSetSlotEncoder(RegistryHelper.registryAccess());
        ContainerSlotSync.bind(scheduler, RegistryHelper.registryAccess());
    }

    @AfterAll
    static void stopEngine() throws InterruptedException {
        ContainerSlotSync.unbind();
        scheduler.shutdown(Duration.ZERO);
        assertTrue(scheduler.awaitTermination(Duration.ofSeconds(10L)), "the test engine must stop");
    }

    @Test
    void twentyFourBroadcastsSendEveryPacketExactlyOnce() {
        final SlotCase slotCase = SlotCase.idle(SLOTS, pattern());

        final DiffMenu reference = DiffMenu.of(slotCase);
        final DiffMenu candidate = DiffMenu.of(slotCase);
        assertTrue(reference.vanillaTick(encoder).count() == 0, "the fixture must start in sync");

        // broadcast one: the pipeline has no result yet and the menu is in sync, so nothing is sent
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the warm-up capture must finish");
        assertEquals(0, candidate.sent(encoder).count(), "a menu that is in sync must not send");

        final List<byte[]> expected = new ArrayList<>();
        final List<byte[]> actual = new ArrayList<>();
        for (int tick = 0; tick < TICKS; tick++) {
            move(reference, tick);
            move(candidate, tick);
            // the reference sends this tick's changes now
            expected.addAll(reference.vanillaTick(encoder).packets());
            // and the candidate applies the capture that was built before them, exactly one broadcast later
            candidate.ticked();
            assertTrue(candidate.awaitIdle(), "tick " + tick + ": the capture must finish");
            actual.addAll(candidate.sent(encoder).packets());
        }
        // the capture of the last tick is applied by the broadcast after it
        candidate.ticked();
        actual.addAll(candidate.sent(encoder).packets());
        assertTrue(candidate.awaitIdle(), "the capture of the last tick must finish before the class ends");

        final ByteStream expectedStream = ByteStream.of(expected);
        final ByteStream actualStream = ByteStream.of(actual);
        assertEquals(expectedStream.count(), actualStream.count(),
            "every change must reach the client once: the reference sent " + expectedStream.count()
                + " packet(s), the pipeline sent " + actualStream.count());
        final Optional<ByteDiff> difference = ByteDiff.first(expectedStream, actualStream);
        assertTrue(difference.isEmpty(), () -> "the sequences must be byte identical: "
            + difference.map(ByteDiff::describe).orElse(""));
        assertEquals(expectedStream.totalBytes(), actualStream.totalBytes(), "the payload totals must agree");
        assertEquals(TICKS * PER_TICK, expectedStream.count(), "the scenario must really move slots every tick");
    }

    @Test
    void theCaptureSeesTheClientTheNextBroadcastWillHave() {
        final SlotCase slotCase = SlotCase.idle(SLOTS, pattern());
        final DiffMenu candidate = DiffMenu.of(slotCase);
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the warm-up capture must finish");
        candidate.sent(encoder);

        move(candidate, 0);
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the capture with the diff must finish");

        final ContainerSyncMetrics.Snapshot beforeApply = ContainerSlotSync.metrics().snapshot();
        candidate.ticked();
        assertEquals(PER_TICK, candidate.sent(encoder).count(), "the applying broadcast must send the two slots");
        final ContainerSyncMetrics.Snapshot afterApply = ContainerSlotSync.metrics().snapshot();
        assertEquals(1L, afterApply.applied() - beforeApply.applied(), "the result must be applied, not fall back");

        // the projection the capture read at the end of the applying broadcast is what the client holds:
        // the applied stacks, i.e. the menu content, for every slot
        for (int slot = 0; slot < SLOTS; slot++) {
            final RemoteSlot remote = candidate.menu().remoteSlots.get(slot);
            final ItemStack projected = remote.projected();
            assertNotNull(projected, "slot " + slot + ": the projection must be known after a send");
            assertTrue(ItemStack.matches(projected, candidate.get(slot)),
                "slot " + slot + ": the capture must see the client as post-apply");
        }

        // the capture the applying broadcast submitted has to be in hand before the next one, exactly like
        // the gate steps the pipeline: a broadcast that finds no result falls back to the synchronous loop
        // by design (a tick never waits for the pool), and on a loaded runner the worker can easily miss the
        // 50 ms between two broadcasts. this test is about the quiet broadcast applying its own result, so
        // the pool is gated instead of the assertion being relaxed.
        assertTrue(candidate.awaitIdle(), "the capture of the applying broadcast must finish");

        // and the broadcast right after it applies that capture without sending anything: a capture built
        // before the apply would still see the pre-send client and send the same two slots again
        candidate.ticked();
        assertEquals(0, candidate.sent(encoder).count(),
            "the broadcast after an apply must not send the applied slots a second time");
        final ContainerSyncMetrics.Snapshot afterQuiet = ContainerSlotSync.metrics().snapshot();
        assertEquals(0L, afterQuiet.inlineFallbacks() - afterApply.inlineFallbacks(),
            "a quiet broadcast with a result in hand must never run the synchronous loop");
        assertEquals(1L, afterQuiet.applied() - afterApply.applied(),
            "the quiet broadcast must apply a result of its own, not fall back to the synchronous loop");
        assertTrue(candidate.awaitIdle(), "the capture of the quiet broadcast must finish");
    }

    @Test
    void theFirstBroadcastOfAMenuIsAWarmUpNotAFallback() {
        final SlotCase slotCase = SlotCase.idle(SLOTS, pattern());
        final DiffMenu candidate = DiffMenu.of(slotCase);
        final ContainerSyncMetrics.Snapshot before = ContainerSlotSync.metrics().snapshot();
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the warm-up capture must finish");
        final ContainerSyncMetrics.Snapshot after = ContainerSlotSync.metrics().snapshot();

        assertEquals(1L, after.captures() - before.captures(), "the first broadcast must capture");
        assertEquals(1L, after.warmUps() - before.warmUps(),
            "a first broadcast has no result because nothing was ever submitted: that is a warm up");
        assertEquals(0L, after.inlineFallbacks() - before.inlineFallbacks(),
            "there was nothing to do, so the async path was not refused");
    }

    @Test
    void aResultThatCannotBeAppliedIsAFallbackNotAWarmUp() {
        final SlotCase slotCase = SlotCase.idle(SLOTS, pattern());
        final DiffMenu candidate = DiffMenu.of(slotCase);
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the warm-up capture must finish");
        candidate.sent(encoder);

        move(candidate, 0);
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the capture with the diff must finish");
        // the slot the result is about to send moves again before the result is applied, so the region
        // has to do the work the pool was asked to do
        candidate.set(0, new ItemStack(Items.GOLD_INGOT, 5));

        final ContainerSyncMetrics.Snapshot before = ContainerSlotSync.metrics().snapshot();
        candidate.ticked();
        final ContainerSyncMetrics.Snapshot after = ContainerSlotSync.metrics().snapshot();

        assertEquals(1L, after.inlineFallbacks() - before.inlineFallbacks(),
            "a result that arrived too late is a tick the synchronous loop had to serve");
        assertEquals(0L, after.warmUps() - before.warmUps(),
            "the menu had already captured, so nothing about this tick is a warm up");
        assertTrue(after.staleDrops() - before.staleDrops() >= 1L, "and the result must be counted as stale");
        assertTrue(candidate.sent(encoder).count() > 0, "the region must send the newer value itself");
        assertTrue(candidate.awaitIdle(), "the capture of the fallback tick must finish");
    }

    /**
     * Builds the content the scenario starts with: a filled even slot, an empty odd slot.
     *
     * @return the content
     */
    private static List<ItemStack> pattern() {
        final List<ItemStack> content = new ArrayList<>(SLOTS);
        for (int slot = 0; slot < SLOTS; slot++) {
            content.add(slot % 2 == 0 ? new ItemStack(Items.STONE, 1 + slot % 5) : ItemStack.EMPTY);
        }
        return content;
    }

    /**
     * Moves the slots one tick owns. Slot {@code 2t} and slot {@code 2t + 1} only ever move on tick
     * {@code t}, so the sequence never sends a value that a later tick already replaced.
     *
     * @param menu menu to move
     * @param tick tick index, from zero
     */
    private static void move(final DiffMenu menu, final int tick) {
        menu.set(tick * PER_TICK, new ItemStack(Items.BEDROCK, 1 + tick));
        menu.set(tick * PER_TICK + 1, new ItemStack(Items.PAPER, 1 + tick));
    }
}
