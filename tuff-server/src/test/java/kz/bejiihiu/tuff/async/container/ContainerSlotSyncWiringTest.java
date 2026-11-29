package kz.bejiihiu.tuff.async.container;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeConsumer;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.internal.engine.impl.ComputeSchedulers;
import kz.bejiihiu.tuff.compute.internal.util.ComputeClock;
import kz.bejiihiu.tuff.parity.ByteDiff;
import kz.bejiihiu.tuff.parity.ByteStream;
import kz.bejiihiu.tuff.parity.Seeded;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The wiring: the patched menu really goes through the offloaded path, the consumer really exists on
 * the engine, and the counters really reach the report.
 *
 * <p>The byte parity itself is the other class's job. This one answers the questions a review asks
 * first: is the call site in place, does the engine see us, and does the operator see the numbers.
 */
@AllFeatures
@Timeout(300)
class ContainerSlotSyncWiringTest {

    private static final long SEED = 20261130L;

    private static final int WORKERS = 2;

    private static AsyncComputeScheduler scheduler;

    private static ContainerSetSlotEncoder encoder;

    @BeforeAll
    static void startEngine() {
        final ComputeSettings defaults = ComputeSettings.defaults();
        final ComputeSettings settings = new ComputeSettings(
            new ComputeSettings.Workers(WORKERS, 1, WORKERS, Duration.ofSeconds(5L), "Tuff Container Wiring"),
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
    void thePatchedBroadcastCapturesAndAppliesThroughTheConsumer() {
        final SlotCase slotCase = SlotCase.generate(Seeded.of(SEED).fork(1L));
        final DiffMenu candidate = DiffMenu.of(slotCase);
        final ContainerSyncMetrics.Snapshot before = ContainerSlotSync.metrics().snapshot();

        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the first tick must submit a capture");
        slotCase.applyTo(candidate, 0);
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the second tick must submit another one");

        final ContainerSyncMetrics.Snapshot after = ContainerSlotSync.metrics().snapshot();
        assertTrue(after.captures() - before.captures() >= 2L, "the patched broadcast must capture");
        assertEquals(1L, after.applied() - before.applied(), "and the next broadcast must apply the result");

        final ComputeConsumer consumer = scheduler.consumer(ContainerSlotSync.CONSUMER_ID).orElseThrow();
        assertEquals(ContainerSlotSync.CONSUMER_ID, consumer.id());
        assertEquals(1024, consumer.policy().maxQueuedTasks(), "the capture queue must stay bounded");
        assertTrue(consumer.allows(ComputeTaskType.CUSTOM, ComputePriority.NORMAL),
            "the consumer must accept the task type the path submits");
    }

    @Test
    void theReportLinesCarryTheCounters() {
        final List<String> lines = ContainerSlotSync.reportLines();
        assertEquals(2, lines.size(), lines.toString());
        assertTrue(lines.getFirst().contains("container slot diff: "), lines.getFirst());
        assertTrue(lines.getFirst().contains("warm-up(s)"), lines.getFirst());
        assertTrue(lines.getFirst().contains("inline fallback(s)"), lines.getFirst());
        assertTrue(lines.getFirst().contains("stale"), lines.getFirst());
        assertTrue(lines.get(1).contains("assembled off the region"), lines.get(1));
        System.out.println("[tuff-container] report:");
        for (final String line : lines) {
            System.out.println("[tuff-container] " + line);
        }
    }

    @Test
    void aClosedMenuCannotLeakItsCaptureIntoTheMenuThatTakesItsPlace() {
        final SlotCase slotCase = SlotCase.generate(Seeded.of(SEED).fork(2L));
        final DiffMenu closed = DiffMenu.of(slotCase);
        closed.ticked();
        assertTrue(closed.awaitIdle(), "the closed menu must leave a capture in flight");

        // the menu is closed and the container id is reused, which is the case a state keyed by menu
        // identity has to survive
        final DiffMenu reopened = DiffMenu.of(slotCase);
        reopened.ticked();

        assertEquals(0, reopened.sent(encoder).count(), "a new menu must not receive the old capture");
        assertEquals(0, closed.sent(encoder).count(), "a closed menu must not send anything");
        assertTrue(reopened.awaitIdle(), "the capture of the reopened menu must finish before the class ends");
    }

    @Test
    void aSuppressedMenuNeitherCapturesNorSendsAndResumesAfterwards() {
        final SlotCase slotCase = SlotCase.generate(Seeded.of(SEED).fork(4L));
        final DiffMenu reference = DiffMenu.of(slotCase);
        final DiffMenu candidate = DiffMenu.of(slotCase);
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the warm-up capture must finish");
        candidate.sent(encoder);

        candidate.menu().suppressRemoteUpdates();
        // every slot moves, so the reference definitely has something to send once the menu resumes
        slotCase.fillAll(reference);
        slotCase.fillAll(candidate);
        final long capturesBefore = ContainerSlotSync.metrics().snapshot().captures();
        candidate.ticked();

        assertEquals(0, candidate.sent(encoder).count(), "a suppressed menu must not send");
        assertEquals(capturesBefore, ContainerSlotSync.metrics().snapshot().captures(),
            "a suppressed menu must not capture either");

        candidate.menu().resumeRemoteUpdates();
        final ByteStream expected = reference.vanillaTick(encoder);
        candidate.ticked();
        assertTrue(candidate.awaitIdle(), "the resume must capture the diff");
        candidate.ticked();
        final ByteStream actual = candidate.sent(encoder);

        assertTrue(expected.count() > 0, "the case must actually have something to send");
        final Optional<ByteDiff> difference = ByteDiff.first(expected, actual);
        assertTrue(difference.isEmpty(), () -> difference.map(ByteDiff::describe).orElse(""));
        assertTrue(candidate.awaitIdle(), "the capture of the resumed tick must finish before the class ends");
    }
}
