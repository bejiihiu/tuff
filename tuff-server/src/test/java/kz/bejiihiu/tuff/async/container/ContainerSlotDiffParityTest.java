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
import kz.bejiihiu.tuff.parity.Seeded;
import net.minecraft.network.HashedStack;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The gate: the offloaded diff must produce the packets the synchronous path produces.
 *
 * <p>Every case builds two menus with the same content, the same client projection and the same state
 * id. The reference menu runs vanilla's own loop, the menu under test runs the patched
 * {@code broadcastChanges} - capture on the region, compare and encode on a real compute worker, apply
 * on the next broadcast. Both send through the same recording synchronizer and both payloads are
 * encoded with the production encoder, so the comparison is byte level and covers the state ids.
 *
 * <p>A case is a sequence of {@link SlotCase#TICKS} broadcasts, and the comparison covers the whole
 * sequence. That is the point of the gate: the pipeline applies one broadcast late, so a per broadcast
 * comparison would compare packet one of the wrong tick with packet one of the wrong tick and pass on a
 * path that re-sends every applied packet on the broadcast after it.
 */
@AllFeatures
@Timeout(1800)
class ContainerSlotDiffParityTest {

    /**
     * Seed of the whole gate. A failure prints the derived per case seed, so one case replays alone.
     */
    private static final long SEED = 20261129L;

    /**
     * Cases the gate runs.
     */
    private static final int CASES = 10_000;

    private static final int WORKERS = 2;

    private static AsyncComputeScheduler scheduler;

    private static ContainerSetSlotEncoder encoder;

    @BeforeAll
    static void startEngine() {
        final ComputeSettings defaults = ComputeSettings.defaults();
        final ComputeSettings settings = new ComputeSettings(
            new ComputeSettings.Workers(WORKERS, 1, WORKERS, Duration.ofSeconds(5L), "Tuff Container Parity"),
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
    void tenThousandSeededSequencesSendTheBytesTheSynchronousPathSends() {
        final Seeded run = Seeded.of(SEED);
        int sentCases = 0;
        long expectedPackets = 0L;
        long actualPackets = 0L;
        long expectedBytes = 0L;
        long actualBytes = 0L;
        for (int caseIndex = 0; caseIndex < CASES; caseIndex++) {
            final int index = caseIndex;
            final Seeded seeded = run.fork(caseIndex);
            final SlotCase slotCase = SlotCase.generate(seeded);
            final DiffMenu reference = DiffMenu.of(slotCase);
            final DiffMenu candidate = DiffMenu.of(slotCase);

            // broadcast zero: both menus are in sync with what the client holds, so neither sends
            assertTrue(reference.vanillaTick(encoder).count() == 0, "the fixture must start in sync");
            candidate.ticked();
            assertTrue(candidate.awaitIdle(), "case " + index + ": the warm-up capture must finish");
            assertTrue(candidate.sent(encoder).count() == 0, "the fixture must start in sync");

            final List<byte[]> expected = new ArrayList<>();
            final List<byte[]> actual = new ArrayList<>();
            for (int tick = 0; tick < SlotCase.TICKS; tick++) {
                slotCase.applyTo(reference, tick);
                slotCase.applyTo(candidate, tick);
                expected.addAll(reference.vanillaTick(encoder).packets());
                candidate.ticked();
                assertTrue(candidate.awaitIdle(), "case " + index + ", tick " + tick + ": the capture must finish");
                actual.addAll(candidate.sent(encoder).packets());
            }
            // the capture of the last tick is applied by the broadcast after it
            candidate.ticked();
            actual.addAll(candidate.sent(encoder).packets());

            final ByteStream expectedStream = ByteStream.of(expected);
            final ByteStream actualStream = ByteStream.of(actual);
            final Optional<ByteDiff> difference = ByteDiff.first(expectedStream, actualStream);
            assertTrue(difference.isEmpty(), () -> "case " + index + " (seed " + seeded.seed() + ", "
                + slotCase.describe() + "): " + difference.map(ByteDiff::describe).orElse(""));
            assertEquals(expectedStream.count(), actualStream.count(), "case " + index + " (seed "
                + seeded.seed() + ", " + slotCase.describe() + "): the packet counts must agree");
            expectedPackets += expectedStream.count();
            actualPackets += actualStream.count();
            expectedBytes += expectedStream.totalBytes();
            actualBytes += actualStream.totalBytes();
            if (expectedStream.count() > 0) {
                sentCases++;
            }
        }
        assertTrue(sentCases > CASES / 2, "most cases must actually send something, got " + sentCases);
        System.out.println("[tuff-container] parity: " + CASES + " cases of " + SlotCase.TICKS
            + " broadcast(s), seed " + SEED + ", 0 mismatches, " + sentCases + " cases sent something, "
            + expectedPackets + " reference packet(s), " + actualPackets + " candidate packet(s), "
            + expectedBytes + " reference byte(s), " + actualBytes + " candidate byte(s)");
    }

    @Test
    void aSlotThatMovesWhileTheCaptureIsInFlightFallsBackToTheSynchronousPath() {
        final SlotCase slotCase = SlotCase.generate(Seeded.of(SEED).fork(7L));
        final DiffMenu reference = DiffMenu.of(slotCase);
        final DiffMenu candidate = DiffMenu.of(slotCase);
        assertTrue(reference.vanillaTick(encoder).count() == 0, "the fixture must start in sync");
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the warm-up capture must finish");
        candidate.sent(encoder);

        // every slot moves, so the capture the worker is about to compute has work for all of them
        slotCase.fillAll(reference);
        slotCase.fillAll(candidate);
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the capture must finish");
        // and one of the slots the result is about to send moves again before it is applied
        slotCase.flipOne(reference);
        slotCase.flipOne(candidate);

        final long staleBefore = ContainerSlotSync.metrics().snapshot().staleDrops();
        final long fallbackBefore = ContainerSlotSync.metrics().snapshot().inlineFallbacks();
        final ByteStream expected = reference.vanillaTick(encoder);
        candidate.ticked();
        final ByteStream actual = candidate.sent(encoder);

        final Optional<ByteDiff> difference = ByteDiff.first(expected, actual);
        assertTrue(difference.isEmpty(), () -> "the fallback must be the vanilla loop: "
            + difference.map(ByteDiff::describe).orElse(""));
        assertTrue(expected.count() > 0, "the case must actually have something to send");
        assertTrue(ContainerSlotSync.metrics().snapshot().staleDrops() > staleBefore,
            "a slot that moved after the capture must be observed as stale, not applied");
        assertTrue(ContainerSlotSync.metrics().snapshot().inlineFallbacks() > fallbackBefore,
            "a result that cannot be applied must be counted as a tick that ran the synchronous loop");
    }

    @Test
    void aClientSideHashIsResolvedExactlyLikeTheSynchronousPath() {
        final SlotCase slotCase = SlotCase.generate(Seeded.of(SEED).fork(3L));
        final DiffMenu reference = DiffMenu.of(slotCase);
        final DiffMenu candidate = DiffMenu.of(slotCase);
        assertTrue(reference.vanillaTick(encoder).count() == 0, "the fixture must start in sync");
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the warm-up capture must finish");
        candidate.sent(encoder);

        // everything moves, then the client reports slot 0 as it is and slot 1 as something else
        slotCase.fillAll(reference);
        slotCase.fillAll(candidate);
        final HashedStack matching = HashedStack.create(candidate.get(0), RecordingSynchronizer.hasher());
        final HashedStack different =
            HashedStack.create(new ItemStack(Items.BEDROCK, 3), RecordingSynchronizer.hasher());
        reference.menu().setRemoteSlotUnsafe(0, matching);
        candidate.menu().setRemoteSlotUnsafe(0, matching);
        reference.menu().setRemoteSlotUnsafe(1, different);
        candidate.menu().setRemoteSlotUnsafe(1, different);

        final ByteStream expected = reference.vanillaTick(encoder);
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the capture must finish");
        candidate.ticked();
        final ByteStream actual = candidate.sent(encoder);

        final Optional<ByteDiff> difference = ByteDiff.first(expected, actual);
        assertTrue(difference.isEmpty(), () -> "a hashed slot must not be resent: "
            + difference.map(ByteDiff::describe).orElse(""));
        // slot 0 kept its content and the client already had it, so neither side may have sent it
        assertEquals(slotCase.slots() - 1, expected.count(), "the matching hash must suppress one packet");
    }

    @Test
    void theCountersOfAppliedResultsMatchWhatWasSent() {
        final SlotCase slotCase = SlotCase.generate(Seeded.of(SEED).fork(11L));
        final DiffMenu candidate = DiffMenu.of(slotCase);
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the warm-up capture must finish");
        candidate.sent(encoder);

        // every slot moves, so the capture definitely has work and the tick after it sends for sure
        slotCase.fillAll(candidate);
        candidate.ticked();
        assertTrue(candidate.awaitIdle());
        candidate.sent(encoder);

        final ContainerSyncMetrics.Snapshot before = ContainerSlotSync.metrics().snapshot();
        candidate.ticked();
        final ByteStream sent = candidate.sent(encoder);
        final ContainerSyncMetrics.Snapshot after = ContainerSlotSync.metrics().snapshot();

        assertEquals(1L, after.applied() - before.applied(), "one result must be applied");
        assertEquals(sent.count(), after.packets() - before.packets(), "the counter must count the packets");
        assertEquals(sent.totalBytes(), after.bytes() - before.bytes(), "the counter must count the payload bytes");
        assertTrue(sent.count() > 0, "the case must actually have something to send");
        // the last broadcast submitted a capture of its own; waiting for it keeps the counters of this
        // run from depending on whether the engine shutdown of the class kills it first
        assertTrue(candidate.awaitIdle(), "the last capture must finish before the class tears the engine down");
    }
}
