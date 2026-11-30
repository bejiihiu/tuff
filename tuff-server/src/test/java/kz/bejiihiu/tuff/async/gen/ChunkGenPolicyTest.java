package kz.bejiihiu.tuff.async.gen;

import ca.spottedleaf.concurrentutil.util.Priority;
import java.time.Duration;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gates the policy: which compute level a Moonrise level becomes, and what limit the consumer gets.
 */
class ChunkGenPolicyTest {

    private final ChunkGenPolicy policy = ChunkGenPolicy.defaults();

    @Test
    void theTopMoonrisePrioritiesMapToCriticalAndTheRestToHigh() {
        assertEquals(ComputePriority.CRITICAL, this.policy.computePriority(Priority.BLOCKING));
        assertEquals(ComputePriority.CRITICAL, this.policy.computePriority(Priority.HIGHEST));
        assertEquals(ComputePriority.CRITICAL, this.policy.computePriority(Priority.HIGHER));
        assertEquals(ComputePriority.CRITICAL, this.policy.computePriority(Priority.HIGH));
        assertEquals(ComputePriority.HIGH, this.policy.computePriority(Priority.NORMAL));
        assertEquals(ComputePriority.HIGH, this.policy.computePriority(Priority.LOW));
        assertEquals(ComputePriority.HIGH, this.policy.computePriority(Priority.LOWER));
        assertEquals(ComputePriority.HIGH, this.policy.computePriority(Priority.LOWEST));
        assertEquals(ComputePriority.HIGH, this.policy.computePriority(Priority.IDLE));
    }

    @Test
    void noGenerationTaskEverReachesTheVirtualLane() {
        for (final Priority priority : Priority.values()) {
            if (priority == Priority.COMPLETING) {
                continue;
            }
            assertFalse(this.policy.computePriority(priority) == ComputePriority.LOW,
                "a generation body must never map to LOW, the virtual lane owns that level");
        }
        assertThrows(IllegalArgumentException.class, () -> this.policy.computePriority(Priority.COMPLETING));
    }

    @Test
    void anAutomaticLimitFollowsTheMoonriseWorkerCount() {
        assertEquals(4, this.policy.resolveLimit(4));
        assertEquals(1, this.policy.resolveLimit(0));
        assertEquals(7, new ChunkGenPolicy(ChunkGenPolicy.CONSUMER_ID, 7, 2.0d).resolveLimit(99));
    }

    @Test
    void theConsumerLimitIsAbsoluteAndNeverExpiresQueuedWork() {
        final ConsumerPolicy consumerPolicy = this.policy.consumerPolicy(5);
        final ConsumerPolicy.AbsoluteLimit limit =
            assertInstanceOf(ConsumerPolicy.AbsoluteLimit.class, consumerPolicy.concurrencyLimit());
        assertEquals(5, limit.permits());
        assertEquals(5, consumerPolicy.resolveConcurrencyLimit(1));
        assertEquals(5, consumerPolicy.resolveConcurrencyLimit(64));
        assertEquals(ChunkGenPolicy.DEFAULT_FAIR_SHARE_WEIGHT, consumerPolicy.fairShareWeight(), 1.0e-9d);
        assertFalse(consumerPolicy.expiresQueuedTasks(), "a chunk that waited too long must not be dropped");
        assertEquals(Duration.ZERO, consumerPolicy.maxQueueWait());
    }

    @Test
    void anInvalidPolicyIsRejected() {
        assertThrows(IllegalArgumentException.class,
            () -> new ChunkGenPolicy(" ", ChunkGenPolicy.AUTOMATIC, 1.0d));
        assertThrows(IllegalArgumentException.class,
            () -> new ChunkGenPolicy(ChunkGenPolicy.CONSUMER_ID, 0, 1.0d));
        assertThrows(IllegalArgumentException.class,
            () -> new ChunkGenPolicy(ChunkGenPolicy.CONSUMER_ID, 1, 0.0d));
        assertTrue(ChunkGenPolicy.defaults().consumerId().equals("chunk-generation"));
    }
}
