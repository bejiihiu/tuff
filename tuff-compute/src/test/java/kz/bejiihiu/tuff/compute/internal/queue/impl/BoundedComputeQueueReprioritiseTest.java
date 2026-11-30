package kz.bejiihiu.tuff.compute.internal.queue.impl;

import java.time.Duration;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.internal.queue.ComputeQueue.ConsumerAdmission;
import kz.bejiihiu.tuff.compute.internal.queue.QueueEntry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gates the queue side of {@code ComputeTaskHandle#setPriority}: a move relocates an entry without
 * re-offering it, so neither its age nor its place in the new bucket is rewritten.
 */
class BoundedComputeQueueReprioritiseTest {

    private static final ConsumerAdmission ADMIT_ALL = consumerId -> true;

    private final TestSupport.TestClock clock = new TestSupport.TestClock();
    private long sequence;

    @Test
    void aMovedTaskIsDispatchedFirstAndKeepsItsPlaceForEqualLevels() {
        final BoundedComputeQueue queue = this.queue();
        final QueueEntry first = this.entry("a", ComputePriority.NORMAL);
        final QueueEntry middle = this.entry("a", ComputePriority.NORMAL);
        final QueueEntry last = this.entry("a", ComputePriority.NORMAL);
        queue.offer(first);
        queue.offer(middle);
        queue.offer(last);

        final QueueEntry moved = queue.reprioritise(middle, ComputePriority.CRITICAL);

        assertEquals(ComputePriority.CRITICAL, moved.priority());
        assertEquals(middle.sequence(), moved.sequence());
        assertEquals(middle.submittedAtNanos(), moved.submittedAtNanos());
        assertEquals(moved, queue.poll(ADMIT_ALL));
        // the two equal entries that were not moved keep their original order
        assertEquals(first, queue.poll(ADMIT_ALL));
        assertEquals(last, queue.poll(ADMIT_ALL));
        assertNull(queue.poll(ADMIT_ALL));
    }

    @Test
    void aMoveKeepsTheDepthCountersAndOnlyRedistributesTheLevels() {
        final BoundedComputeQueue queue = this.queue();
        queue.offer(this.entry("a", ComputePriority.NORMAL));
        final QueueEntry middle = this.entry("a", ComputePriority.NORMAL);
        queue.offer(middle);
        queue.offer(this.entry("b", ComputePriority.NORMAL));

        assertEquals(3, queue.size());
        assertEquals(3, queue.queuedAtLevel(ComputePriority.NORMAL.level()));

        queue.reprioritise(middle, ComputePriority.HIGH);

        assertEquals(3, queue.size());
        assertEquals(2, queue.size("a"));
        assertEquals(2, queue.queuedAtLevel(ComputePriority.NORMAL.level()));
        assertEquals(1, queue.queuedAtLevel(ComputePriority.HIGH.level()));
        assertEquals(0, queue.queuedAtLevel(ComputePriority.CRITICAL.level()));
    }

    @Test
    void aMoveDoesNotResetAging() {
        final BoundedComputeQueue queue = this.queue();
        // one second per aging step, two levels of boost available
        final QueueEntry waiting = this.entry("a", ComputePriority.LOW);
        queue.offer(waiting);
        this.clock.advance(Duration.ofSeconds(2));

        final QueueEntry moved = queue.reprioritise(waiting, ComputePriority.NORMAL);
        assertEquals(waiting.submittedAtNanos(), moved.submittedAtNanos());

        // the moved entry already holds two aging steps from its original submission, so a fresh
        // CRITICAL task (level 3) and the moved NORMAL task (level 1 + 2 steps) tie, and the older
        // sequence wins. Losing the timestamp would put it behind instead.
        final QueueEntry fresh = this.entry("a", ComputePriority.CRITICAL);
        queue.offer(fresh);
        assertEquals(moved, queue.poll(ADMIT_ALL));
        assertEquals(fresh, queue.poll(ADMIT_ALL));
    }

    @Test
    void aMoveDownWorksToo() {
        final BoundedComputeQueue queue = this.queue();
        final QueueEntry critical = this.entry("a", ComputePriority.CRITICAL);
        final QueueEntry normal = this.entry("a", ComputePriority.NORMAL);
        queue.offer(critical);
        queue.offer(normal);

        queue.reprioritise(critical, ComputePriority.NORMAL);

        assertEquals(2, queue.queuedAtLevel(ComputePriority.NORMAL.level()));
        assertEquals(0, queue.queuedAtLevel(ComputePriority.CRITICAL.level()));
        assertEquals(critical.taskId(), queue.poll(ADMIT_ALL).taskId());
        assertEquals(normal.taskId(), queue.poll(ADMIT_ALL).taskId());
    }

    @Test
    void refusedMovesLeaveTheQueueUntouched() {
        final BoundedComputeQueue queue = this.queue();
        final QueueEntry entry = this.entry("a", ComputePriority.NORMAL);
        queue.offer(entry);

        assertNull(queue.reprioritise(entry, ComputePriority.NORMAL), "same level is not a move");
        assertNull(queue.reprioritise(this.entry("ghost", ComputePriority.NORMAL), ComputePriority.HIGH),
            "an entry that is not queued cannot be moved");
        assertNull(queue.reprioritise(this.unknownConsumerEntry(), ComputePriority.HIGH),
            "an unknown consumer has no bucket to move in");

        // a worker takes it: after the claim there is nothing left to relocate
        assertEquals(entry, queue.poll(ADMIT_ALL));
        assertNull(queue.reprioritise(entry, ComputePriority.HIGH), "a claimed entry is not queued any more");
        assertTrue(queue.isEmpty());
    }

    @Test
    void aSecondMoveFollowsTheEntryFromItsNewBucket() {
        final BoundedComputeQueue queue = this.queue();
        final QueueEntry entry = this.entry("a", ComputePriority.NORMAL);
        queue.offer(entry);

        final QueueEntry high = queue.reprioritise(entry, ComputePriority.HIGH);
        assertEquals(ComputePriority.HIGH, high.priority());
        assertNull(queue.reprioritise(entry, ComputePriority.CRITICAL),
            "the old entry is gone, only the moved one is queued");

        final QueueEntry critical = queue.reprioritise(high, ComputePriority.CRITICAL);
        assertEquals(ComputePriority.CRITICAL, critical.priority());
        assertEquals(entry.sequence(), critical.sequence());
        assertEquals(entry.submittedAtNanos(), critical.submittedAtNanos());
        assertSame(critical, queue.peek());
        assertEquals(1, queue.queuedAtLevel(ComputePriority.CRITICAL.level()));
    }

    private QueueEntry unknownConsumerEntry() {
        this.clock.advance(Duration.ofMillis(1));
        // never offered, so the queue has no stream for this id and the move cannot resolve a bucket
        return TestSupport.entry(
            900_000L + this.sequence,
            "no-such-consumer",
            ComputePriority.NORMAL,
            ++this.sequence,
            this.clock.nanoTime()
        );
    }

    private QueueEntry entry(final String consumer, final ComputePriority priority) {
        this.clock.advance(Duration.ofMillis(1));
        return TestSupport.entry(++this.sequence, consumer, priority, this.sequence, this.clock.nanoTime());
    }

    private BoundedComputeQueue queue() {
        final BoundedComputeQueue queue = new BoundedComputeQueue(
            64,
            TestSupport.scheduling(ComputeSettings.Scheduling.Strategy.WEIGHTED_FAIR, 2),
            ConsumerPolicy.defaults(),
            this.clock
        );
        queue.registerConsumer("a", ConsumerPolicy.defaults());
        queue.registerConsumer("b", ConsumerPolicy.defaults());
        return queue;
    }
}
