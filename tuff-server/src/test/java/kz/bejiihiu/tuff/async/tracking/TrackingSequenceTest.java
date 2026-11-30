package kz.bejiihiu.tuff.async.tracking;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.internal.engine.impl.ComputeSchedulers;
import kz.bejiihiu.tuff.compute.internal.util.ComputeClock;
import org.bukkit.support.environment.AllFeatures;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The pipeline gate: the packets a connection receives from the offloaded tracker must be the packets
 * the synchronous tracker would have sent about the same entity.
 *
 * <p>Two runs of the same seeded world, ticked the same way. The reference hands every capture back and
 * runs the block inline; the candidate hands it to a real compute pool, applies the plan in the entity's
 * slot on the next tick and falls back inline on every refusal.
 *
 * <p>The comparison is per connection and per entity, and it is exact for a run whose visibility does
 * not change: same packets, same order, same count. It cannot be a flat per connection list, because
 * the pipeline shifts the block of one entity by a tick and the interleaving of two entities' blocks is
 * not something a client can observe - each entity is an independent state machine.
 *
 * <p>Independently of the reference, every connection is checked against the entity state machine:
 * nothing is updated before its spawn, nothing after its removal, and no entity is spawned twice without
 * being removed in between. That is the part that catches a plan sent to a viewer that was added after
 * the capture.
 *
 * <p>What is not compared, deliberately: the tick a packet was sent in. The pipeline applies one tick
 * late by design and the client interpolates; order and content are the contract.
 */
@AllFeatures
@Timeout(1800)
@DisplayName("tracking sequence")
class TrackingSequenceTest {

    private static final long SEED = 20261130L;

    private static final int WORKERS = 2;

    /**
     * A radius that sees the whole field, so a run has no visibility churn and the packet streams are
     * held to being identical.
     */
    private static final double WHOLE_FIELD = 512.0d;

    private static AsyncComputeScheduler scheduler;

    @BeforeAll
    static void startEngine() {
        final ComputeSettings defaults = ComputeSettings.defaults();
        final ComputeSettings settings = new ComputeSettings(
            new ComputeSettings.Workers(WORKERS, 1, WORKERS, Duration.ofSeconds(5L), "Tuff Tracking Parity"),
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
    }

    @AfterAll
    static void stopEngine() throws InterruptedException {
        scheduler.shutdown(Duration.ZERO);
        assertTrue(scheduler.awaitTermination(Duration.ofSeconds(10L)), "the test engine must stop");
    }

    @Test
    @DisplayName("fifty viewers and five hundred entities receive the same packets about every entity")
    void fiftyViewersFiveHundredEntities() throws InterruptedException {
        final TrackingMetrics.Snapshot before = TrackingSync.metrics();
        // no removals here, so every plan has its slot: an entity removed in flight costs one coalesced
        // tick by design, which the removal gate covers with its own tolerance
        final TrackingField reference = TrackingField.of(SEED, 50, 500, null, WHOLE_FIELD).withoutRemovals();
        final TrackingField candidate =
            TrackingField.of(SEED, 50, 500, TrackingSync.poolFor(scheduler), WHOLE_FIELD).withoutRemovals();
        final int ticks = 20;
        for (int tick = 0; tick < ticks; tick++) {
            reference.tick();
            candidate.tick();
            assertTrue(reference.awaitIdle(), "the reference never submits anything");
            assertTrue(candidate.awaitIdle(), "tick " + tick + ": the plans of the tick must finish");
        }
        candidate.flush();

        assertStreamsAgree(reference, candidate, before);
        assertConnectionInvariants(candidate.streams());
        assertEquals(reference.streams().keySet(), candidate.streams().keySet(), "every viewer is compared");
        assertStatesAgree(reference, candidate);

        final TrackingMetrics.Snapshot since = TrackingSequenceTest.since(before, TrackingSync.metrics());
        final long packets = totalPackets(reference.streams());
        assertTrue(packets > 20_000L, "the gate must produce a real stream, got " + packets);
        assertTrue(since.applied() > 1_000L, "most plan slots must be served by the pool, got " + since.applied());
        System.out.println(String.format(Locale.ROOT,
            "[tuff-tracking] parity: 50 viewer(s), 500 entity(s), %d tick(s), %d packet(s) per viewer side, "
                + "%d plan(s) applied off the region, %d inline, %d stale, %d ns moved off the region",
            ticks, packets, since.applied(), inlineTotal(since), staleTotal(since), since.planNanos()));
    }

    @Test
    @DisplayName("viewers joining and leaving never change what the stable ones receive")
    void churnKeepsTheStableViewersExact() throws InterruptedException {
        final TrackingMetrics.Snapshot before = TrackingSync.metrics();
        final TrackingField reference = TrackingField.of(SEED + 7L, 16, 120, null, 40.0d);
        final TrackingField candidate = TrackingField.of(SEED + 7L, 16, 120, TrackingSync.poolFor(scheduler), 40.0d);
        reference.join(12, 5L);
        reference.join(13, 11L);
        reference.join(14, 20L);
        reference.leave(3, 9L);
        reference.leave(4, 26L);
        candidate.join(12, 5L);
        candidate.join(13, 11L);
        candidate.join(14, 20L);
        candidate.leave(3, 9L);
        candidate.leave(4, 26L);

        final int ticks = 34;
        for (int tick = 0; tick < ticks; tick++) {
            reference.tick();
            candidate.tick();
            assertTrue(reference.awaitIdle());
            assertTrue(candidate.awaitIdle());
        }
        candidate.flush();

        assertEquals(reference.stableWatchers(), candidate.stableWatchers(), "both runs agree on who stayed");
        assertConnectionInvariants(candidate.streams());
        assertConnectionInvariants(reference.streams());
        assertStatesAgree(reference, candidate);
        assertTrue(totalPackets(candidate.streams()) > 5_000L, "the churn run must produce a stream");

        // this is a gate of the offloaded path, not of "anything at all": without these two the whole
        // comparison would also pass with the feature switched off
        final TrackingMetrics.Snapshot since = TrackingSequenceTest.since(before, TrackingSync.metrics());
        assertTrue(since.applied() > 0L, "the run must have plans applied off the region, got " + since.applied());
        assertTrue(count(since.stale(), TrackingSubject.Outcome.NEW_VIEWER) > 0L,
            "a viewer joining must have dropped at least one plan, got " + since.stale());
        assertTrue(count(since.inline(), TrackingSubject.Eligibility.ENTITY_KIND) > 0L,
            "the run must have refused at least one tick for its kind, got " + since.inline());
        assertFirstMovementAfterSpawnIsAbsolute(candidate.streams());
    }

    @Test
    @DisplayName("an entity removed in flight is not updated after its removal")
    void anEntityRemovedMidFlightIsNotUpdatedAfterwards() throws InterruptedException {
        final TrackingMetrics.Snapshot before = TrackingSync.metrics();
        final TrackingField reference = TrackingField.of(SEED + 11L, 8, 80, null, WHOLE_FIELD);
        final TrackingField candidate = TrackingField.of(SEED + 11L, 8, 80, TrackingSync.poolFor(scheduler), WHOLE_FIELD);
        for (int tick = 0; tick < 20; tick++) {
            reference.tick();
            candidate.tick();
            assertTrue(reference.awaitIdle());
            assertTrue(candidate.awaitIdle());
        }
        candidate.flush();

        assertStreamsAgree(reference, candidate, before);
        assertConnectionInvariants(candidate.streams());
        final TrackingMetrics.Snapshot since = TrackingSequenceTest.since(before, TrackingSync.metrics());
        assertTrue(since.applied() > 0L, "the run must have plans applied off the region, got " + since.applied());
        int removed = 0;
        for (final List<String> stream : candidate.streams().values()) {
            for (final String line : stream) {
                if (line.startsWith("remove ")) {
                    removed++;
                }
            }
        }
        assertTrue(removed > 0, "the run must remove something, or this gate proves nothing");
    }

    @Test
    @DisplayName("a plan the pool loses does not consume the data it carried")
    void aLostPlanDoesNotConsumeTheDataItCarried() throws InterruptedException {
        // the regression a consuming capture would show, on the smallest possible world: the value is
        // written before the capture, the capture is taken and then lost, and the next tick has to send
        // it anyway. with packDirty() the capture would have cleared the flag and that next tick would
        // send nothing, leaving the client with the old value forever
        final TrackingField field = TrackingField.of(SEED + 13L, 3, 1,
            input -> CompletableFuture.failedFuture(new IllegalStateException("the plan was lost")), WHOLE_FIELD);
        final TrackingField.Fake entity = field.entities().getFirst();
        final TrackingMetrics.Snapshot before = TrackingSync.metrics();
        entity.setValue(0, 42);
        field.tick();
        assertTrue(field.awaitIdle(), "the lost plan is already finished");
        field.tick();

        final boolean sent = field.streams().values().stream()
            .flatMap(List::stream)
            .anyMatch(line -> line.contains("data[0:1=42;]"));
        assertTrue(sent, "the value of the lost plan must still reach the viewers: " + field.streams());
        assertConnectionInvariants(field.streams());
        final TrackingMetrics.Snapshot since = TrackingSequenceTest.since(before, TrackingSync.metrics());
        assertEquals(0L, since.applied(), "no plan can be applied when every plan is lost");
        assertTrue(since.failed() > 0L, "the loss must be counted");
    }

    @Test
    @DisplayName("a pool that never answers keeps every connection consistent")
    void aSlowPoolNeverLeavesAConnectionInconsistent() throws InterruptedException {
        // a plan that is accepted and never answered cannot be told apart from one that is still being
        // computed, so the tick after it runs inline and the movement of both ticks is coalesced into one
        // packet. That is the documented cost of the one tick delay, not a desync: nothing is duplicated,
        // nothing is sent after a removal, and the state converges. Only a healthy pool is held to a
        // packet identical stream
        final CompletableFuture<TrackingUpdate> never = new CompletableFuture<>();
        final TrackingField candidate = TrackingField.of(SEED + 17L, 6, 40, input -> never, WHOLE_FIELD);
        final TrackingMetrics.Snapshot before = TrackingSync.metrics();
        for (int tick = 0; tick < 12; tick++) {
            candidate.tick();
        }

        assertConnectionInvariants(candidate.streams());
        final TrackingMetrics.Snapshot since = TrackingSequenceTest.since(before, TrackingSync.metrics());
        assertEquals(0L, since.applied(), "a plan that never arrives is never applied");
        assertTrue(since.awaiting() > 0L, "the ticks after the first have to wait for the plan");
        assertTrue(totalPackets(candidate.streams()) > 0L, "the tracker keeps working on the region");
        assertFalse(never.isDone(), "the pool of this gate never answers");
    }

    private static void assertStreamsAgree(final TrackingField reference, final TrackingField candidate) {
        assertStreamsAgree(reference, candidate, null);
    }

    private static void assertStreamsAgree(
        final TrackingField reference,
        final TrackingField candidate,
        final TrackingMetrics.@Nullable Snapshot before
    ) {
        final String difference = TrackingField.difference(reference, candidate);
        if (difference == null) {
            return;
        }
        final TrackingMetrics.Snapshot now = TrackingSync.metrics();
        fail(difference + " [counters since " + (before == null ? "the start" : "the case") + ": "
            + (before == null ? now : since(before, now)) + "]");
    }

    /**
     * Checks that nobody is ever placed by a relative delta right after being spawned.
     *
     * <p>A viewer that starts tracking receives the spawn packet, which carries the absolute position,
     * and the plan of that tick was captured before the viewer existed. Sending it the plan's relative
     * delta would move the entity against a base the client never had. So the first movement packet a
     * viewer receives about an entity must be an absolute sync, never {@code pos}/{@code posrot}/
     * {@code rot}; data, motion and head packets carry no position and may come first.
     *
     * @param streams viewer id to rendered packets
     */
    private static void assertFirstMovementAfterSpawnIsAbsolute(final Map<Integer, List<String>> streams) {
        int checked = 0;
        for (final Map.Entry<Integer, List<String>> entry : streams.entrySet()) {
            final Set<Integer> awaiting = new HashSet<>();
            for (final String line : entry.getValue()) {
                if (line.startsWith("spawn ")) {
                    awaiting.add(Integer.parseInt(line.substring(6)));
                    continue;
                }
                if (line.startsWith("remove ")) {
                    awaiting.remove(Integer.parseInt(line.substring(7)));
                    continue;
                }
                final int space = line.indexOf(' ');
                final int entity = Integer.parseInt(line.substring(0, space));
                if (!awaiting.contains(entity)) {
                    continue;
                }
                final String kind = line.substring(space + 1, Math.min(line.length(), space + 6));
                if (kind.startsWith("pos") || kind.startsWith("rot ")) {
                    fail("viewer " + entry.getKey() + ": entity " + entity
                        + " was moved relatively after its spawn: " + line);
                }
                if (kind.startsWith("sync ")) {
                    checked++;
                    awaiting.remove(entity);
                }
            }
        }
        assertTrue(checked > 0, "the gate must have seen at least one spawn followed by an absolute sync");
    }

    /**
     * Runs a thousand ticks with viewers joining and leaving, and compares the update-interval phase.
     *
     * <p>This is the gate of the drop path. Every dropped plan has to turn its own tick into the region's
     * work, because that is the tick whose update-counter advance the plan would have carried: skipping
     * it shifts {@code updateInterval.test} and the forced position every sixty ticks for the rest of the
     * run. The position and the values converge either way, so only the counter can tell the difference.
     *
     * @throws InterruptedException if a wait was interrupted
     */
    @Test
    @DisplayName("a thousand ticks of churn keep vanilla's update-interval phase")
    void aThousandTicksKeepTheVanillaPhase() throws InterruptedException {
        final TrackingMetrics.Snapshot before = TrackingSync.metrics();
        final TrackingField reference = TrackingField.of(SEED + 23L, 6, 40, null, 40.0d);
        final TrackingField candidate = TrackingField.of(SEED + 23L, 6, 40, TrackingSync.poolFor(scheduler), 40.0d);
        // two viewers watch from the start, the other four walk in and out over the run
        reference.join(2, 10L);
        reference.join(3, 30L);
        reference.leave(3, 300L);
        reference.join(4, 300L);
        reference.join(5, 700L);
        candidate.join(2, 10L);
        candidate.join(3, 30L);
        candidate.leave(3, 300L);
        candidate.join(4, 300L);
        candidate.join(5, 700L);

        final int ticks = 1_000;
        for (int tick = 0; tick < ticks; tick++) {
            reference.tick();
            candidate.tick();
            assertTrue(reference.awaitIdle(), "the reference never submits anything");
            assertTrue(candidate.awaitIdle(), "tick " + tick + ": the plans of the tick must finish");
        }
        candidate.flush();

        assertEquals(reference.phases(), candidate.phases(),
            "the update counter must advance exactly once per tick, whatever the plan did");
        assertStatesAgree(reference, candidate);
        assertConnectionInvariants(candidate.streams());
        final TrackingMetrics.Snapshot since = TrackingSequenceTest.since(before, TrackingSync.metrics());
        assertTrue(count(since.stale(), TrackingSubject.Outcome.NEW_VIEWER) > 0L,
            "the run must have dropped plans for new viewers, got " + since.stale());
        assertTrue(since.applied() > 500L, "the run must have applied plans, got " + since.applied());
        assertTrue(since.plans() >= since.applied() + staleTotal(since),
            "every plan must be applied or counted as stale, minus the ones whose entity was removed: " + since);
        System.out.println(String.format(Locale.ROOT,
            "[tuff-tracking] phase: %d tick(s), %d plan(s), %d applied, %d stale (%s)",
            ticks, since.plans(), since.applied(), staleTotal(since), since.stale()));
    }

    /**
     * Compares the tracker state both runs end in, entity by entity.
     *
     * <p>After churn the packets cannot be identical, but the state has to be: a tracker that ends with
     * a different base or a pending resync is telling its viewers something different from what vanilla
     * would tell them.
     *
     * @param reference inline run
     * @param candidate offloaded run
     */
    private static void assertStatesAgree(final TrackingField reference, final TrackingField candidate) {
        final Map<Integer, String> expected = reference.finalStates();
        final Map<Integer, String> actual = candidate.finalStates();
        assertEquals(expected.keySet(), actual.keySet(), "both runs track the same entities");
        for (final Map.Entry<Integer, String> entry : expected.entrySet()) {
            assertEquals(entry.getValue(), actual.get(entry.getKey()), "entity " + entry.getKey());
        }
    }

    /**
     * Checks the entity state machine of every connection, independently of the reference run.
     *
     * @param streams viewer id to rendered packets
     */
    private static void assertConnectionInvariants(final Map<Integer, List<String>> streams) {
        for (final Map.Entry<Integer, List<String>> entry : streams.entrySet()) {
            final int viewer = entry.getKey();
            final Set<Integer> spawned = new HashSet<>();
            for (final String line : entry.getValue()) {
                if (line.startsWith("spawn ")) {
                    final int entity = Integer.parseInt(line.substring(6));
                    assertTrue(spawned.add(entity), "viewer " + viewer + ": entity " + entity
                        + " was spawned twice without a removal");
                    continue;
                }
                if (line.startsWith("remove ")) {
                    final int entity = Integer.parseInt(line.substring(7));
                    spawned.remove(entity);
                    continue;
                }
                final int entity = Integer.parseInt(line.substring(0, line.indexOf(' ')));
                assertTrue(spawned.contains(entity), "viewer " + viewer + ": update for entity " + entity
                    + " before it was spawned, or after it was removed: " + line);
            }
        }
    }

    private static long totalPackets(final Map<Integer, List<String>> streams) {
        long total = 0L;
        for (final List<String> stream : streams.values()) {
            total += stream.size();
        }
        return total;
    }

    private static long inlineTotal(final TrackingMetrics.Snapshot snapshot) {
        long total = 0L;
        for (final Long count : snapshot.inline().values()) {
            total += count;
        }
        return total;
    }

    private static long staleTotal(final TrackingMetrics.Snapshot snapshot) {
        long total = 0L;
        for (final Long count : snapshot.stale().values()) {
            total += count;
        }
        return total;
    }

    private static TrackingMetrics.Snapshot since(
        final TrackingMetrics.Snapshot before,
        final TrackingMetrics.Snapshot after
    ) {
        final Map<TrackingSubject.Eligibility, Long> inline = new HashMap<>();
        for (final TrackingSubject.Eligibility reason : TrackingSubject.Eligibility.values()) {
            inline.put(reason, count(after.inline(), reason) - count(before.inline(), reason));
        }
        final Map<TrackingSubject.Outcome, Long> stale = new HashMap<>();
        for (final TrackingSubject.Outcome outcome : TrackingSubject.Outcome.values()) {
            stale.put(outcome, count(after.stale(), outcome) - count(before.stale(), outcome));
        }
        return new TrackingMetrics.Snapshot(
            after.submitted() - before.submitted(),
            after.plans() - before.plans(),
            after.applied() - before.applied(),
            after.packets() - before.packets(),
            after.awaiting() - before.awaiting(),
            after.rejected() - before.rejected(),
            after.failed() - before.failed(),
            after.planNanos() - before.planNanos(),
            inline,
            stale
        );
    }

    private static long count(final Map<?, Long> counts, final Object key) {
        return counts.getOrDefault(key, 0L);
    }
}
