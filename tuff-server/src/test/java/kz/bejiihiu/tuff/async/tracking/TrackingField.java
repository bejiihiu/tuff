package kz.bejiihiu.tuff.async.tracking;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import kz.bejiihiu.tuff.parity.Seeded;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundProjectilePowerPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.entity.PositionStep;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * A tracked world without a server: the entity and player layouts, the per tick mutations and the
 * per connection packet stream, all deterministic.
 *
 * <p>This is the seam the feature needs. A real {@code ServerLevel} cannot be built in a test JVM, and
 * the tracker's dangerous properties - order, duplication, loss, the base of the relative codec - are
 * exactly the properties a live server would take hours to show. So the rig models the same field set
 * as the server entity and drives the production pipeline through {@link TrackingSubject}, which is
 * what makes the two runs comparable: the same layout, the same mutations, the same planner, the only
 * difference being whether a capture goes through a pool or runs inline.
 *
 * <p>A run is deterministic in the sense that matters: identical input produces identical output. The
 * completion order of the plans is not forced, because it must not matter - a plan that misses its slot
 * falls back to the inline block.
 *
 * <p>What is deliberately not modelled: passengers, minecarts, item frames, clipping flags of an item
 * entity, attribute and velocity syncs and map data. Those never leave the region, and the rig only
 * asserts that they are counted as inline refusals.
 */
final class TrackingField {

    /**
     * How long a gate waits for one tick's plans before the next tick applies them.
     */
    private static final Duration IDLE = Duration.ofSeconds(30L);

    /**
     * How many packets a removal may swallow.
     *
     * <p>Four, which is one plan: the entity was removed before the slot of the plan that was in flight,
     * so that plan's motion, position, data and head rotation are lost and the removal is the last word
     * about the entity. More than that is not a removal, it is a lost stream.
     */
    private static final int MAX_COALESCED_PACKETS = 4;

    private final List<Fake> entities = new ArrayList<>();

    private final List<Watcher> watchers = new ArrayList<>();

    private final Map<Integer, List<String>> streams = new LinkedHashMap<>();

    private final TrackingPool pool;

    private final Seeded mutations;

    private final double radius;

    private long tick;

    private int nextEntityId = 1;

    private boolean removals = true;

    private TrackingField(final long seed, final TrackingPool pool, final double radius) {
        this.pool = pool;
        this.mutations = Seeded.of(seed);
        this.radius = radius;
    }

    /**
     * Builds a world.
     *
     * @param seed        seed of the layout and of every mutation
     * @param players     how many viewers exist at the start
     * @param entityCount how many tracked entities exist at the start
     * @param pool        pool captures are handed to, or {@code null} for the inline reference
     * @param radius      how far a viewer can see, in blocks
     * @return the world
     */
    static TrackingField of(
        final long seed,
        final int players,
        final int entityCount,
        final @Nullable TrackingPool pool,
        final double radius
    ) {
        final TrackingField field = new TrackingField(seed, pool == null ? TrackingField::inline : pool, radius);
        final Seeded layout = Seeded.of(seed).fork(999L);
        for (int index = 0; index < players; index++) {
            field.watchers.add(new Watcher(index, new Vec3(layout.nextInt(64), 64.0d, layout.nextInt(64)),
                !layout.chance(5)));
        }
        for (int index = 0; index < entityCount; index++) {
            field.addEntity(layout);
        }
        return field;
    }

    /**
     * The reference pool: it answers "there is nowhere to send this", so every tick runs inline.
     *
     * @param input the capture
     * @return always {@code null}
     */
    private static CompletableFuture<TrackingUpdate> inline(final TrackingInput input) {
        return null;
    }

    private void addEntity(final Seeded layout) {
        final Fake entity = new Fake(this.nextEntityId++);
        entity.position = new Vec3(layout.nextInt(64), 64.0d, layout.nextInt(64));
        entity.yRot = layout.nextInt(360) - 180;
        entity.xRot = layout.nextInt(180) - 90;
        entity.yHeadRot = entity.yRot;
        entity.base = entity.position;
        entity.period = layout.chance(70) ? 3 : 20;
        entity.trackDelta = layout.chance(30);
        entity.itemEntity = layout.chance(10);
        this.entities.add(entity);
    }

    /**
     * Turns entity removal off for a run whose streams are compared exactly.
     *
     * <p>An entity that is removed before the slot of its plan loses that plan, and the tick after it
     * coalesces two ticks into one packet - a packet that never existed in the reference. That is
     * harmless for the client (the removal is the last word) and it is covered by its own gate, but it
     * makes a flat packet comparison meaningless, so the exact gate runs without removals.
     *
     * @return this field, for chaining
     */
    TrackingField withoutRemovals() {
        this.removals = false;
        return this;
    }

    /**
     * Runs one region tick: mutations, view updates, then the tracker slot of every entity.
     */
    void tick() {
        this.tick++;
        for (final Watcher watcher : this.watchers) {
            watcher.joined = watcher.joinAt <= this.tick;
            watcher.left = watcher.left || watcher.leaveAt > 0 && watcher.leaveAt <= this.tick;
        }
        for (final Watcher watcher : this.watchers) {
            if (watcher.joined && !watcher.left && this.mutations.chance(2)) {
                watcher.position = new Vec3(this.mutations.nextInt(64), 64.0d, this.mutations.nextInt(64));
            }
        }
        for (final Fake entity : this.entities) {
            entity.mutate(this.mutations, this.removals);
        }
        for (final Fake entity : this.entities) {
            if (entity.removed) {
                continue;
            }
            entity.updateWatchers(this.watchers, this.radius);
            entity.serve(this.tick, this.pool);
        }
    }

    /**
     * Waits for the plans of the tick that just ran, so the next tick applies them.
     *
     * @return {@code true} when nothing is in flight any more
     * @throws InterruptedException if the wait was interrupted
     */
    boolean awaitIdle() throws InterruptedException {
        for (final Fake entity : this.entities) {
            if (!entity.tracking.awaitIdle(IDLE)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Applies the plans that are still waiting for their slot, without advancing the world.
     *
     * <p>A run ends one plan short of its reference by construction, because the last capture belongs
     * to the tick after the last one. This steps that last slot, exactly as the next tick would.
     */
    void flush() {
        for (final Fake entity : this.entities) {
            if (!entity.removed) {
                entity.tracking.applyPending(entity, this.tick);
            }
        }
    }

    /**
     * Returns the packet stream of every viewer, in order.
     *
     * @return viewer id to rendered packets
     */
    Map<Integer, List<String>> streams() {
        if (this.streams.isEmpty()) {
            for (final Watcher watcher : this.watchers) {
                this.streams.put(watcher.id, watcher.stream);
            }
        }
        return this.streams;
    }

    /**
     * Returns the final tracker state of every entity, for a run that went through churn.
     *
     * <p>The packets of such a run cannot be identical - a plan that was captured before a viewer
     * appeared is dropped and its movement is coalesced into the next one - but the state the tracker
     * ends in must be the same, or the client's picture of the entity is not.
     *
     * @return entity id to a rendering of its tracker state
     */
    Map<Integer, String> finalStates() {
        final Map<Integer, String> states = new TreeMap<>();
        for (final Fake entity : this.entities) {
            states.put(entity.id, entity.content());
        }
        return states;
    }

    /**
     * Returns the update counter of every entity that is still tracked, the phase of its interval.
     *
     * <p>An entity that is removed before the slot of its plan loses that plan, and with it the one
     * counter advance the plan carried - the removal is the last word about the entity, so nothing is
     * desynced, but its frozen counter is not comparable. Every surviving entity must match vanilla's.
     *
     * @return entity id to its counter
     */
    Map<Integer, Integer> phases() {
        final Map<Integer, Integer> phases = new TreeMap<>();
        for (final Fake entity : this.entities) {
            if (!entity.removed) {
                phases.put(entity.id, entity.phase());
            }
        }
        return phases;
    }

    /**
     * Returns the ids of the viewers that were present for the whole run.
     *
     * @return stable viewer ids
     */
    Set<Integer> stableWatchers() {
        final Set<Integer> stable = new LinkedHashSet<>();
        for (final Watcher watcher : this.watchers) {
            if (watcher.joinAt <= 1 && watcher.leaveAt == 0) {
                stable.add(watcher.id);
            }
        }
        return stable;
    }

    /**
     * Schedules a viewer to join at a tick.
     *
     * @param watcherId viewer slot
     * @param at        tick it starts watching
     */
    void join(final int watcherId, final long at) {
        this.watchers.get(watcherId).joinAt = at;
    }

    /**
     * Schedules a viewer to leave at a tick.
     *
     * @param watcherId viewer slot
     * @param at        tick it stops watching
     */
    void leave(final int watcherId, final long at) {
        this.watchers.get(watcherId).leaveAt = at;
    }

    /**
     * Returns the entities of the world.
     *
     * @return the entities in tracker order
     */
    List<Fake> entities() {
        return this.entities;
    }

    /**
     * Returns the current tick.
     *
     * @return the tick
     */
    long tickNumber() {
        return this.tick;
    }

    /**
     * Renders the first difference between two runs.
     *
     * <p>The comparison is per viewer and per entity, not one flat list. A tracker sends the packets of
     * an entity as one block, so replacing a block with a one tick later block of another entity is not
     * a difference a client can see: entities are independent state machines and the client applies
     * their packets independently. What must be identical is the sequence a viewer receives about one
     * entity, and that is what is compared.
     *
     * @param reference inline run
     * @param candidate offloaded run
     * @return a description, or {@code null} when every stream agrees
     */
    static @Nullable String difference(final TrackingField reference, final TrackingField candidate) {
        final Map<Integer, List<String>> expected = reference.streams();
        final Map<Integer, List<String>> actual = candidate.streams();
        for (final Map.Entry<Integer, List<String>> entry : expected.entrySet()) {
            final Map<Integer, List<String>> left = byEntity(entry.getValue());
            final Map<Integer, List<String>> right = byEntity(actual.getOrDefault(entry.getKey(), List.of()));
            for (final Map.Entry<Integer, List<String>> entity : left.entrySet()) {
                final List<String> want = entity.getValue();
                final List<String> got = right.getOrDefault(entity.getKey(), List.of());
                if (coalescedIntoRemoval(want, got)) {
                    continue;
                }
                final int shared = Math.min(want.size(), got.size());
                for (int index = 0; index < shared; index++) {
                    if (!want.get(index).equals(got.get(index))) {
                        return "viewer " + entry.getKey() + ", entity " + entity.getKey() + ", packet " + index
                            + ": expected " + want.get(index) + ", got " + got.get(index)
                            + " [want " + want.size() + ", got " + got.size()
                            + ", want around " + around(want, index) + ", got around " + around(got, index) + "]";
                    }
                }
                if (want.size() != got.size()) {
                    return "viewer " + entry.getKey() + ", entity " + entity.getKey() + ": expected "
                        + want.size() + " packet(s), got " + got.size()
                        + (want.size() > shared ? ", first missing " + want.get(shared) : "");
                }
            }
            if (!left.keySet().equals(right.keySet())) {
                return "viewer " + entry.getKey() + ": entities " + left.keySet() + " against " + right.keySet();
            }
        }
        return null;
    }

    /**
     * Answers whether the candidate stream is the reference stream with updates coalesced before the
     * removal.
     *
     * <p>An entity that is removed, or whose plan misses its slot, loses the packets of the ticks that
     * were coalesced into the next one. The client gets the removal, which is the last word on the
     * entity, so a missing update before it is invisible - but the spawn and the order are not, and
     * neither is a packet that the candidate invented.
     *
     * @param want reference stream of one entity for one viewer
     * @param got  candidate stream of the same
     * @return {@code true} when only updates were dropped before the same removal
     */
    private static boolean coalescedIntoRemoval(final List<String> want, final List<String> got) {
        if (got.isEmpty() || want.isEmpty()) {
            return false;
        }
        final String removal = got.getLast();
        if (!removal.startsWith("remove ") || !removal.equals(want.getLast())) {
            return false;
        }
        int reference = 0;
        int dropped = 0;
        for (int candidate = 0; candidate < got.size() - 1; candidate++) {
            while (reference < want.size() - 1 && !want.get(reference).equals(got.get(candidate))) {
                if (want.get(reference).startsWith("spawn ")) {
                    // a spawn is never coalesced away
                    return false;
                }
                if (++dropped > MAX_COALESCED_PACKETS) {
                    return false;
                }
                reference++;
            }
            if (reference >= want.size() - 1) {
                return false;
            }
            reference++;
        }
        for (; reference < want.size() - 1; reference++) {
            if (want.get(reference).startsWith("spawn ") || ++dropped > MAX_COALESCED_PACKETS) {
                return false;
            }
        }
        return true;
    }

    /**
     * Groups one viewer's stream by the entity each packet is about, keeping the order.
     *
     * @param stream rendered packets of one viewer
     * @return entity id to that entity's packets
     */
    private static Map<Integer, List<String>> byEntity(final List<String> stream) {
        final Map<Integer, List<String>> groups = new LinkedHashMap<>();
        for (final String line : stream) {
            groups.computeIfAbsent(entityOf(line), ignored -> new ArrayList<>()).add(line);
        }
        return groups;
    }

    /**
     * Renders a window of a stream around one packet, for a failure message.
     *
     * @param stream packets
     * @param index  the packet the window is around
     * @return the rendering
     */
    private static String around(final List<String> stream, final int index) {
        final int from = Math.max(0, index - 2);
        final int to = Math.min(stream.size(), index + 3);
        return stream.subList(from, to).toString();
    }

    private static int entityOf(final String line) {        if (line.startsWith("spawn ")) {
            return Integer.parseInt(line.substring(6));
        }
        if (line.startsWith("remove ")) {
            return Integer.parseInt(line.substring(7));
        }
        return Integer.parseInt(line.substring(0, line.indexOf(' ')));
    }

    /**
     * One player, as far as tracking is concerned.
     */
    static final class Watcher {

        private final int id;
        private Vec3 position;
        private final boolean canSee;
        private final List<String> stream = new ArrayList<>();
        private long joinAt = 1L;
        private long leaveAt;
        private boolean joined;
        private boolean left;

        private Watcher(final int id, final Vec3 position, final boolean canSee) {
            this.id = id;
            this.position = position;
            this.canSee = canSee;
        }
    }

    /**
     * One tracked entity: the field set of {@code ServerEntity} plus the entity values the block reads.
     */
    static final class Fake implements TrackingSubject {

        private final int id;
        private final TrackingState tracking = new TrackingState();
        private final Set<Watcher> viewers = new LinkedHashSet<>();
        private final Lerp lerp = new Lerp();
        private final Data data = new Data();

        private Vec3 position = Vec3.ZERO;
        private Vec3 base = Vec3.ZERO;
        private Vec3 deltaMovement = Vec3.ZERO;
        private Vec3 lastSentMovement = Vec3.ZERO;
        private float yRot;
        private float xRot;
        private float yHeadRot;
        private boolean onGround = true;
        private byte lastSentYRot;
        private byte lastSentXRot;
        private byte lastSentYHeadRot;
        private int tickCount;
        private int teleportDelay;
        private boolean wasRiding;
        private boolean wasOnGround = true;
        private boolean needsSync;
        private boolean forceStateResync;
        private boolean syncPosition;
        private long resyncSeq;
        private boolean removed;
        private int period = 3;
        private boolean trackDelta;
        private boolean itemEntity;
        private boolean verticalCollision;
        private boolean horizontalCollision;
        private boolean requiresPrecisePosition;
        private boolean attributes;
        private boolean velocity;
        private boolean passenger;
        private boolean itemFrame;

        private Fake(final int id) {
            this.id = id;
        }

        /**
         * Moves the entity and changes its data for one tick.
         *
         * @param seeded   deterministic random of the run
         * @param removals whether the entity may be removed by this tick
         */
        void mutate(final Seeded seeded, final boolean removals) {
            if (this.removed) {
                return;
            }
            if (seeded.chance(30)) {
                this.position = this.position.add(
                    seeded.nextInt(3) * 0.25d - 0.25d, 0.0d, seeded.nextInt(3) * 0.25d - 0.25d);
                this.yRot = this.yRot + (seeded.nextInt(41) - 20);
                this.xRot = this.xRot + (seeded.nextInt(11) - 5);
                this.yHeadRot = this.yRot + (seeded.nextInt(41) - 20);
                this.onGround = seeded.chance(80);
            }
            if (seeded.nextInt(200) == 0) {
                // a teleport sized jump that stays inside the field, so it exercises the absolute sync
                this.position = new Vec3(
                    clamp(this.position.x + seeded.nextInt(17) - 8),
                    64.0d,
                    clamp(this.position.z + seeded.nextInt(17) - 8)
                );
            }
            if (seeded.chance(10)) {
                this.syncPosition = true;
            }
            if (seeded.chance(20)) {
                final int changes = 1 + seeded.nextInt(2);
                for (int change = 0; change < changes; change++) {
                    this.data.set(seeded.nextInt(3), seeded.nextInt(100));
                }
            }
            if (seeded.chance(5)) {
                this.deltaMovement = new Vec3(seeded.nextInt(20) - 10, seeded.nextInt(20) - 10, seeded.nextInt(20) - 10)
                    .scale(0.01d);
            }
            if (seeded.chance(1)) {
                this.needsSync = true;
            }
            if (seeded.chance(2)) {
                this.requiresPrecisePosition = seeded.chance(50);
            }
            if (seeded.chance(1)) {
                this.attributes = !this.attributes;
            }
            if (seeded.chance(1)) {
                this.velocity = !this.velocity;
            }
            if (seeded.chance(1)) {
                this.verticalCollision = seeded.chance(50);
                this.horizontalCollision = seeded.chance(50);
            }
            if (seeded.chance(1)) {
                // a kind that has to stay on the region: a passenger or an item frame
                if (seeded.chance(50)) {
                    this.passenger = !this.passenger;
                } else {
                    this.itemFrame = !this.itemFrame;
                }
            }
            if (removals && seeded.nextInt(500) == 0) {
                this.removed = true;
                for (final Watcher watcher : List.copyOf(this.viewers)) {
                    watcher.stream.add("remove " + this.id);
                }
                this.viewers.clear();
            }
        }

        private static double clamp(final double value) {
            return Math.max(0.0d, Math.min(63.0d, value));
        }

        /**
         * Adds and removes viewers for this tick, as vanilla's visibility pass does.
         *
         * @param watchers every player of the run
         * @param radius   how far a viewer can see
         */
        void updateWatchers(final List<Watcher> watchers, final double radius) {
            if (this.removed) {
                return;
            }
            for (final Watcher watcher : watchers) {
                if (!watcher.joined || watcher.left) {
                    if (this.viewers.remove(watcher)) {
                        watcher.stream.add("remove " + this.id);
                    }
                    continue;
                }
                final double dx = watcher.position.x - this.position.x;
                final double dz = watcher.position.z - this.position.z;
                final boolean visible = watcher.canSee && dx * dx + dz * dz <= radius * radius;
                if (visible) {
                    if (this.viewers.add(watcher)) {
                        watcher.stream.add("spawn " + this.id);
                        this.resyncSeq++;
                        this.forceStateResync = true;
                    }
                } else if (this.viewers.remove(watcher)) {
                    watcher.stream.add("remove " + this.id);
                }
            }
        }

        /**
         * Runs one tracker tick of this entity: the slot of the previous plan, then this capture.
         *
         * @param tick game time
         * @param pool pool captures are handed to
         */
        void serve(final long tick, final TrackingPool pool) {
            // the slot of the previous tick's plan, before this tick moves the update counter
            final TrackingState.Slot slot = this.tracking.applyPending(this, tick);
            this.lerp.updateTracking(this.position, this.syncPosition);
            if (this.syncPosition) {
                this.tickCount = this.tickCount / this.period * this.period + this.period;
                this.syncPosition = false;
            }
            if (this.tracking.tick(this, tick, pool, slot)) {
                return;
            }
            this.sendInline(tick);
        }

        /**
         * Runs the block on this entity on the region: plan the capture, send it, adopt it.
         *
         * <p>This is the region's own path, so it goes through the same planner the worker would use.
         * That is the point of this rig - what it compares is the pipeline, not the transcription - and
         * the transcription has its own gate against a literal copy of vanilla's block.
         *
         * @param tick game time
         */
        void sendInline(final long tick) {
            final TrackingUpdate update = TrackingPlanner.plan(this.capture(tick));
            this.emit(update);
            this.lerp.clear();
            this.adopt(update);
            // vanilla clears both demands at the end of the block it just ran
            this.needsSync = false;
            this.forceStateResync = false;
        }

        /**
         * Delivers the packets of a plan to the viewers the entity has right now.
         *
         * @param update the plan
         */
        void emit(final TrackingUpdate update) {
            for (final TrackingUpdate.Delivery delivery : update.packets()) {
                final String rendered = render(this.id, delivery.packet());
                for (final Watcher watcher : this.viewers) {
                    watcher.stream.add(rendered);
                }
            }
        }

        private void adopt(final TrackingUpdate update) {
            final TrackingUpdate.NextState next = update.next();
            this.lastSentYRot = next.lastSentYRot();
            this.lastSentXRot = next.lastSentXRot();
            this.lastSentYHeadRot = next.lastSentYHeadRot();
            this.lastSentMovement = next.lastSentMovement();
            this.base = next.positionBase();
            this.tickCount = next.tickCount();
            this.teleportDelay = next.teleportDelay();
            this.wasRiding = next.wasRiding();
            this.wasOnGround = next.wasOnGround();
            final @Nullable List<SynchedEntityData.DirtyValue> sent = update.sentDirty();
            if (sent != null) {
                this.data.clear(sent);
            }
        }

        /**
         * Returns the pipeline slot of this entity, for a gate that steps it.
         *
         * @return the slot
         */
        TrackingState tracking() {
            return this.tracking;
        }

        /**
         * Writes one synched value, as the entity's own tick would.
         *
         * @param id    value id
         * @param value new value
         */
        void setValue(final int id, final int value) {
            this.data.set(id, value);
        }

        /**
         * Renders what the client ends up believing about this entity.
         *
         * <p>Not the tracker's bookkeeping. A coalesced tick legitimately folds two intervals into one,
         * which shifts the phase counter and can leave one dirty flag pending for the tick after the last
         * one - the client gets the same position and the same values, one tick later. The packet gates
         * compare the packets; this compares the content they produce.
         *
         * @return the position and the synched values
         */
        String content() {
            return this.id + " pos=" + this.position + " values=" + this.data.values();
        }

        /**
         * Renders the update counter, so a long run can compare the interval phase of both runs.
         *
         * <p>A plan that is dropped must still advance the counter exactly once for the tick it
         * described; otherwise the phase of {@code updateInterval.test} and of the forced position every
         * sixty ticks drifts away from vanilla for the rest of the run.
         *
         * @return the update counter
         */
        int phase() {
            return this.tickCount;
        }

        @Override
        public Eligibility eligibility() {
            if (this.viewers.isEmpty()) {
                return Eligibility.NO_VIEWERS;
            }
            if (this.passenger || this.itemFrame) {
                return Eligibility.ENTITY_KIND;
            }
            if (this.velocity) {
                return Eligibility.VELOCITY;
            }
            if (this.attributes) {
                return Eligibility.ATTRIBUTES;
            }
            if (this.forceStateResync || this.needsSync || this.tickCount % this.period == 0 || this.data.isDirty()) {
                return Eligibility.READY;
            }
            return Eligibility.NOTHING_TO_SEND;
        }

        @Override
        public TrackingInput capture(final long tick) {
            return new TrackingInput(
                tick,
                this.id,
                this.resyncSeq,
                this.tickCount,
                this.tickCount % this.period == 0,
                this.forceStateResync,
                this.needsSync,
                this.position,
                this.yRot,
                this.xRot,
                this.yHeadRot,
                this.onGround,
                this.lerp.path(this.position),
                this.deltaMovement,
                this.data.peek(),
                this.trackDelta,
                false,
                false,
                0.1d,
                false,
                this.itemEntity,
                this.verticalCollision,
                this.horizontalCollision,
                this.requiresPrecisePosition,
                new TrackingInput.Previous(
                    this.lastSentYRot,
                    this.lastSentXRot,
                    this.lastSentYHeadRot,
                    this.lastSentMovement,
                    this.base,
                    this.teleportDelay,
                    this.wasRiding,
                    this.wasOnGround
                )
            );
        }

        @Override
        public void commitCapture() {
            this.lerp.clear();
        }

        @Override
        public Outcome apply(final TrackingInput captured, final TrackingUpdate update, final long tick) {
            if (this.removed) {
                return Outcome.REMOVED;
            }
            if (this.tickCount != captured.tickCount()) {
                return Outcome.TICK_MISMATCH;
            }
            if (this.resyncSeq != captured.resyncSeq()) {
                return Outcome.NEW_VIEWER;
            }
            if (tick - captured.capturedTick() > TrackingState.MAX_PLAN_AGE_TICKS) {
                return Outcome.TOO_OLD;
            }
            this.emit(update);
            this.adopt(update);
            // a demand raised after the capture belongs to the next tick, exactly as on the region
            if (this.needsSync == captured.needsSync()) {
                this.needsSync = false;
            }
            if (this.forceStateResync == captured.forceStateResync()) {
                this.forceStateResync = false;
            }
            return Outcome.APPLIED;
        }
    }

    /**
     * Renders one packet as the stream a viewer would see.
     *
     * <p>The fields a client acts on are part of the rendering: the delta, the angles, the ground flag,
     * the synched value with its serializer, the head yaw, and the power of a bundle sub packet. Two
     * runs that sent the same packet render the same line.
     *
     * @param entityId entity the packet is about
     * @param packet   the packet
     * @return a stable rendering
     */
    static String render(final int entityId, final Packet<?> packet) {
        if (packet instanceof ClientboundMoveEntityPacket.Pos pos) {
            return entityId + " pos " + pos.getPositionDelta() + " ground=" + pos.isOnGround();
        }
        if (packet instanceof ClientboundMoveEntityPacket.PosRot posRot) {
            return entityId + " posrot " + posRot.getPositionDelta() + " yaw=" + posRot.getYRot()
                + " pitch=" + posRot.getXRot() + " ground=" + posRot.isOnGround();
        }
        if (packet instanceof ClientboundMoveEntityPacket.Rot rot) {
            return entityId + " rot yaw=" + rot.getYRot() + " pitch=" + rot.getXRot() + " ground=" + rot.isOnGround();
        }
        if (packet instanceof ClientboundEntityPositionSyncPacket sync) {
            return entityId + " sync " + sync.position() + " yaw=" + sync.yRot()
                + " pitch=" + sync.xRot() + " ground=" + sync.onGround();
        }
        if (packet instanceof ClientboundSetEntityMotionPacket motion) {
            return entityId + " motion " + motion.movement();
        }
        if (packet instanceof ClientboundSetEntityDataPacket data) {
            final StringBuilder out = new StringBuilder(entityId + " data[");
            for (final SynchedEntityData.DataValue<?> value : data.packedItems()) {
                out.append(value.id()).append(':')
                    .append(EntityDataSerializers.getSerializedId(value.serializer())).append('=')
                    .append(value.value()).append(';');
            }
            return out.append(']').toString();
        }
        if (packet instanceof ClientboundRotateHeadPacket head) {
            return entityId + " head yaw=" + head.getYHeadRot();
        }
        if (packet instanceof ClientboundProjectilePowerPacket power) {
            return entityId + " power " + power.getAccelerationPower();
        }
        if (packet instanceof ClientboundBundlePacket bundle) {
            final StringBuilder out = new StringBuilder(entityId + " bundle[");
            for (final Packet<?> sub : bundle.subPackets()) {
                out.append(render(entityId, sub)).append(';');
            }
            return out.append(']').toString();
        }
        return entityId + " " + packet.type();
    }

    /**
     * The interpolation step of the entity, as the tracker keeps it.
     *
     * <p>The real tracker also carries the movement the client predicted; that only shifts the steps, so
     * it cannot change what the two runs compare.
     */
    static final class Lerp {

        private final List<PositionStep> steps = new ArrayList<>();

        private int ticksSinceLastStep = -1;

        void updateTracking(final Vec3 position, final boolean stepped) {
            this.ticksSinceLastStep++;
            if (stepped) {
                this.add(position);
            }
        }

        private void add(final Vec3 position) {
            if (this.ticksSinceLastStep > 0) {
                this.steps.add(new PositionStep(position, this.ticksSinceLastStep));
                this.ticksSinceLastStep = 0;
            }
        }

        PositionPath path(final Vec3 position) {
            this.add(position);
            return this.steps.isEmpty() ? PositionPath.of(position) : PositionPath.stepped(List.copyOf(this.steps));
        }

        void clear() {
            this.steps.clear();
            this.ticksSinceLastStep = 0;
        }
    }

    /**
     * The synched data of the entity, with the same peek and stamped clear the real one has.
     */
    static final class Data {

        private final int[] values = new int[3];

        private final boolean[] dirty = new boolean[3];

        private final long[] stamps = new long[3];

        private long seq;

        void set(final int id, final int value) {
            if (this.values[id] != value) {
                this.values[id] = value;
                this.dirty[id] = true;
                this.stamps[id] = ++this.seq;
            }
        }

        boolean isDirty() {
            for (final boolean flag : this.dirty) {
                if (flag) {
                    return true;
                }
            }
            return false;
        }

        @Nullable List<SynchedEntityData.DirtyValue> peek() {
            if (!this.isDirty()) {
                return null;
            }
            final List<SynchedEntityData.DirtyValue> values = new ArrayList<>(3);
            for (int id = 0; id < this.values.length; id++) {
                if (this.dirty[id]) {
                    values.add(new SynchedEntityData.DirtyValue(
                        new SynchedEntityData.DataValue<>(id, EntityDataSerializers.INT, this.values[id]),
                        this.stamps[id]
                    ));
                }
            }
            return values;
        }

        void clear(final List<SynchedEntityData.DirtyValue> captured) {
            for (final SynchedEntityData.DirtyValue value : captured) {
                final int id = value.value().id();
                if (this.dirty[id] && this.stamps[id] == value.stamp()) {
                    this.dirty[id] = false;
                }
            }
        }

        String values() {
            return Arrays.toString(this.values);
        }
    }
}

