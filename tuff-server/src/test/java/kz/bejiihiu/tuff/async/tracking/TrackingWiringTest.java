package kz.bejiihiu.tuff.async.tracking;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeConsumer;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.internal.engine.impl.ComputeSchedulers;
import kz.bejiihiu.tuff.compute.internal.util.ComputeClock;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.phys.Vec3;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The wiring of the path: the consumer, its policy, the engine lookup and the report.
 *
 * <p>These are the things that would break silently. A consumer registered under the wrong task type
 * refuses every submission; a policy without a queue bound lets a stalled pool grow without limit; a
 * report that summarises nothing is worse than none. None of it shows up in a packet stream.
 */
@AllFeatures
@DisplayName("tracking wiring")
class TrackingWiringTest {

    private AsyncComputeScheduler scheduler;

    @BeforeEach
    void startEngine() {
        final ComputeSettings defaults = ComputeSettings.defaults();
        this.scheduler = ComputeSchedulers.create(new ComputeSettings(
            new ComputeSettings.Workers(2, 1, 2, Duration.ofSeconds(5L), "Tuff Tracking Wiring"),
            new ComputeSettings.QueueSettings(256, defaults.queue().overflowPolicy()),
            defaults.scheduling(),
            new ComputeSettings.Consumers(ConsumerPolicy.defaults(), Map.of(), true),
            defaults.metrics(),
            defaults.adaptive(),
            ComputeSettings.Lanes.defaults(),
            Duration.ofSeconds(1L)
        ), ComputeClock.system(), 2);
        this.scheduler.start();
    }

    @AfterEach
    void stopEngine() throws InterruptedException {
        this.scheduler.shutdown(Duration.ZERO);
        assertTrue(this.scheduler.awaitTermination(Duration.ofSeconds(10L)), "the test engine must stop");
    }

    @Test
    @DisplayName("the consumer is registered on first use under the id the report prints")
    void theConsumerIsRegisteredOnFirstUse() {
        assertTrue(TrackingSync.registered(this.scheduler), "the first capture registers the consumer");
        final Optional<ComputeConsumer> consumer = this.scheduler.consumer(TrackingSync.CONSUMER_ID);
        assertTrue(consumer.isPresent(), "the consumer must be registered");
        assertEquals("entity-tracking", TrackingSync.CONSUMER_ID, "the id is part of the operator search");
        assertEquals(ComputePriority.NORMAL, consumer.get().maxPriority(), "tracking is ordinary work");
        assertTrue(consumer.get().allowedTaskTypes().contains(ComputeTaskType.CUSTOM), "captures are custom tasks");
        final ConsumerPolicy policy = consumer.get().policy();
        assertTrue(policy.boundsQueue(), "a stalled pool must refuse instead of growing");
        assertEquals(512, policy.maxQueuedTasks(), "the queue is small on purpose");
        assertTrue(policy.expiresQueuedTasks(), "a plan that waited too long is cancelled, not applied");
        assertEquals(Duration.ofSeconds(1L), policy.maxQueueWait(), "one second, not forever");
    }

    @Test
    @DisplayName("a capture goes to the pool under this consumer and comes back as a plan")
    void aCaptureComesBackAsAPlan() throws Exception {
        final TrackingInput input = new TrackingInput(
            12L,
            4,
            0L,
            0,
            true,
            false,
            false,
            new Vec3(1.0d, 64.0d, 2.0d),
            0.0f,
            0.0f,
            0.0f,
            true,
            PositionPath.of(new Vec3(1.0d, 64.0d, 2.0d)),
            Vec3.ZERO,
            null,
            false,
            false,
            false,
            0.1d,
            false,
            false,
            false,
            false,
            false,
            new TrackingInput.Previous((byte) 0, (byte) 0, (byte) 0, Vec3.ZERO, new Vec3(1.0d, 64.0d, 2.0d), 0, false, true)
        );
        final TrackingUpdate update = TrackingSync.submit(this.scheduler, input).get(10, TimeUnit.SECONDS);
        assertEquals(4, update.entityId(), "the plan belongs to the captured entity");
        assertEquals(1, update.next().tickCount(), "and it advanced the counter");
        assertEquals(1, update.packets().size(), "the zero delta of a fresh entity is still a packet");
    }

    @Test
    @DisplayName("a stopped engine takes nothing, so the tick is the region's")
    void aStoppedEngineTakesNothing() {
        this.scheduler.shutdown(Duration.ZERO);
        assertNull(TrackingSync.submit(this.scheduler, input()), "a scheduler that is not running is not a pool");
        // and the production lookup answers the same when there is no engine at all
        assertNull(TrackingSync.submit(input()), "no engine means no pool");
    }

    @Test
    @DisplayName("the report block names the path and its reasons")
    void theReportNamesThePath() {
        final List<String> lines = TrackingSync.reportLines();
        assertEquals(2, lines.size(), "the block is a summary line and a detail line");
        assertTrue(lines.getFirst().startsWith("  entity tracking:"), "the summary line: " + lines.getFirst());
        assertTrue(lines.getFirst().contains("capture(s)"), "captures are counted: " + lines.getFirst());
        assertTrue(lines.getFirst().contains("inline"), "the refusals are broken down by reason");
        assertTrue(lines.getLast().contains("descriptor(s) built off the region"), "the detail line: " + lines.getLast());
        assertTrue(lines.getLast().contains("ns per plan"), "the cost of the moved work is measured");
    }

    /**
     * A capture that is never submitted, for the lookup tests.
     *
     * @return a plain capture
     */
    private static TrackingInput input() {
        return new TrackingInput(
            0L,
            1,
            0L,
            0,
            true,
            false,
            false,
            Vec3.ZERO,
            0.0f,
            0.0f,
            0.0f,
            true,
            PositionPath.of(Vec3.ZERO),
            Vec3.ZERO,
            null,
            false,
            false,
            false,
            0.1d,
            false,
            false,
            false,
            false,
            false,
            new TrackingInput.Previous((byte) 0, (byte) 0, (byte) 0, Vec3.ZERO, Vec3.ZERO, 0, false, true)
        );
    }
}
