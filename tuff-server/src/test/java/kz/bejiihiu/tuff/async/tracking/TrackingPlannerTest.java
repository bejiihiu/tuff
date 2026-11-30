package kz.bejiihiu.tuff.async.tracking;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import kz.bejiihiu.tuff.parity.Seeded;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.phys.Vec3;
import org.bukkit.support.environment.AllFeatures;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The planner on its own, before anything runs on a pool.
 *
 * <p>A gap in the movement decision would show up in every gate downstream as a different packet stream,
 * without saying which decision was wrong, so the arithmetic is pinned here first: the cases are
 * hand-computed against what vanilla's send block does for the same input, and the property test then
 * walks ten thousand random states checking the invariants that must hold for all of them.
 *
 * <p>The property that matters most is the base invariant: a relative delta is only useful if the
 * position it decodes to against the base the client holds is exactly the position the entity has. A
 * planner that moved the base without the region sending anything would pass every packet-count check
 * and still put the entity in the wrong place.
 */
@AllFeatures
@DisplayName("tracking planner")
class TrackingPlannerTest {

    @Test
    @DisplayName("a fresh entity sends a zero delta, not an absolute sync")
    void freshEntitySendsZeroDelta() {
        final In in = new In().position(1.0d, 64.0d, 2.0d).previous(new Vec3(1.0d, 64.0d, 2.0d));
        final TrackingUpdate update = TrackingPlanner.plan(in.build());

        assertEquals(1, update.packets().size(), "a zero delta is one packet");
        final ClientboundMoveEntityPacket.Pos pos =
            assertInstanceOf(ClientboundMoveEntityPacket.Pos.class, update.packets().getFirst().packet());
        final Vec3 decoded = decode(pos.getPositionDelta(), new Vec3(1.0d, 64.0d, 2.0d));
        assertEquals(1.0d, decoded.x, 0.0d, "the delta is measured from the base");
        assertEquals(new Vec3(1.0d, 64.0d, 2.0d), update.next().positionBase(), "the base follows the send");
        assertEquals(1, update.next().tickCount(), "the counter advances once per tick");
    }

    @Test
    @DisplayName("a one block walk sends a relative delta against the base the client has")
    void walkSendsRelativeDelta() {
        final In in = new In()
            .position(2.0d, 64.0d, 2.0d)
            .yRot(90.0f)
            .xRot(22.5f)
            .previous(new Vec3(1.0d, 64.0d, 2.0d));
        final TrackingUpdate update = TrackingPlanner.plan(in.build());

        final ClientboundMoveEntityPacket.PosRot packet =
            assertInstanceOf(ClientboundMoveEntityPacket.PosRot.class, update.packets().getFirst().packet());
        final Vec3 decoded = decode(packet.getPositionDelta(), new Vec3(1.0d, 64.0d, 2.0d));
        assertEquals(2.0d, decoded.x, 0.0d, "the delta is measured from the base");
        assertEquals(90.0f, packet.getYRot(), 0.0f, "the packet carries the same yaw");
        assertEquals((byte) 64, Mth.packDegrees(90.0f), "the rotation travels packed");
        assertEquals(new Vec3(2.0d, 64.0d, 2.0d), update.next().positionBase(), "the base moved with the entity");
    }

    @Test
    @DisplayName("a teleport that does not fit into a short becomes an absolute sync")
    void teleportBecomesAbsoluteSync() {
        final In in = new In().position(500.0d, 64.0d, 2.0d).previous(new Vec3(1.0d, 64.0d, 2.0d));
        final TrackingUpdate update = TrackingPlanner.plan(in.build());

        assertInstanceOf(ClientboundEntityPositionSyncPacket.class, update.packets().getFirst().packet());
        assertEquals(new Vec3(500.0d, 64.0d, 2.0d), update.next().positionBase(), "the base is the new position");
        assertEquals(1, update.next().teleportDelay(), "a delta that does not fit does not reset the delay");
    }

    @Test
    @DisplayName("a forced resync sends the position absolutely even without movement")
    void forcedResyncIsAbsolute() {
        final In in = new In()
            .position(1.0d, 64.0d, 2.0d)
            .previous(new Vec3(1.0d, 64.0d, 2.0d))
            .forceStateResync(true);
        final TrackingUpdate update = TrackingPlanner.plan(in.build());

        assertInstanceOf(ClientboundEntityPositionSyncPacket.class, update.packets().getFirst().packet());
        assertFalse(update.next().wasRiding(), "a normal entity is never a ride");
    }

    @Test
    @DisplayName("a tick with nothing due sends nothing and only advances the counter")
    void idleTickSendsNothing() {
        final In in = new In().intervalDue(false);
        final TrackingUpdate update = TrackingPlanner.plan(in.build());

        assertTrue(update.packets().isEmpty(), "nothing was due");
        assertFalse(update.sentData(), "no data packet either");
        assertNull(update.sentDirty(), "nothing to clear");
        assertEquals(1, update.next().tickCount(), "vanilla still counts the tick");
    }

    @Test
    @DisplayName("dirty data alone is one data packet, delivered to the entity too")
    void dirtyDataIsOnePacket() {
        final SynchedEntityData.DataValue<Integer> value = new SynchedEntityData.DataValue<>(3, EntityDataSerializers.INT, 20);
        final In in = new In().tickCount(1).intervalDue(false).dirty(List.of(new SynchedEntityData.DirtyValue(value, 7L)));
        final TrackingUpdate update = TrackingPlanner.plan(in.build());

        assertEquals(1, update.packets().size(), "one packet for the values");
        final ClientboundSetEntityDataPacket packet =
            assertInstanceOf(ClientboundSetEntityDataPacket.class, update.packets().getFirst().packet());
        assertEquals(List.of(value), packet.packedItems(), "the values are the captured copies");
        assertTrue(update.packets().getFirst().self(), "synched data goes to the entity itself as well");
        assertTrue(update.sentData(), "the plan says the data left");
        assertEquals(List.of(new SynchedEntityData.DirtyValue(value, 7L)), update.sentDirty(), "what to clear");
        assertEquals(new Vec3(0.0d, 0.0d, 0.0d), update.next().positionBase(), "the base did not move");
    }

    @Test
    @DisplayName("an arrow always sends its position, even standing still")
    void arrowAlwaysSendsPosition() {
        final In in = new In().arrow(true);
        final TrackingUpdate update = TrackingPlanner.plan(in.build());

        final @Nullable ClientboundMoveEntityPacket move = first(update.packets(), ClientboundMoveEntityPacket.class);
        assertNotNull(move, "an arrow always sends a movement packet");
        assertTrue(move.hasPosition(), "and it always carries the position");
    }

    @Test
    @DisplayName("a hurting projectile moves together with its power packet")
    void hurtingProjectileBundlesPower() {
        final In in = new In()
            .hurtingProjectile(true)
            .accelerationPower(0.25d)
            .deltaMovement(new Vec3(0.1d, 0.2d, 0.3d))
            .lastSentMovement(Vec3.ZERO)
            .trackDelta(true);
        final TrackingUpdate update = TrackingPlanner.plan(in.build());

        final @Nullable ClientboundBundlePacket bundle = first(update.packets(), ClientboundBundlePacket.class);
        assertNotNull(bundle, "a hurting projectile sends its power with its movement");
        final List<Packet<?>> sub = new ArrayList<>();
        bundle.subPackets().forEach(sub::add);
        assertEquals(2, sub.size(), "movement and power, one bundle");
        assertInstanceOf(ClientboundSetEntityMotionPacket.class, sub.getFirst());
        assertEquals(new Vec3(0.1d, 0.2d, 0.3d), update.next().lastSentMovement(), "the movement is remembered");
    }

    @Test
    @DisplayName("the head rotation travels on its own when nothing else changed")
    void headRotationAlone() {
        final In in = new In().tickCount(1).yHeadRot(180.0f);
        final TrackingUpdate update = TrackingPlanner.plan(in.build());

        assertEquals(1, update.packets().size(), "one packet");
        assertInstanceOf(ClientboundRotateHeadPacket.class, update.packets().getFirst().packet());
        assertEquals((byte) -128, update.next().lastSentYHeadRot(), "the head yaw is remembered packed");
    }

    @Test
    @DisplayName("ten thousand random states keep every invariant of the send block")
    void randomStatesKeepTheInvariants() {
        final Seeded seeded = Seeded.of(20261130L);
        int withPosition = 0;
        int absolute = 0;
        long packets = 0L;
        for (int index = 0; index < 10_000; index++) {
            final Seeded fork = seeded.fork(index);
            final Vec3 base = new Vec3(fork.nextInt(400) - 200, fork.nextInt(64) + 32, fork.nextInt(400) - 200);
            final Vec3 position = fork.chance(15)
                ? base.add(fork.nextInt(400) - 200, fork.nextInt(64) - 32, fork.nextInt(400) - 200)
                : base.add((fork.nextInt(5) - 2) * 0.25d, 0.0d, (fork.nextInt(5) - 2) * 0.25d);
            final In in = new In()
                .tickCount(fork.nextInt(120))
                .intervalDue(fork.chance(70))
                .position(position)
                .yRot(fork.nextInt(360) - 180)
                .xRot(fork.nextInt(180) - 90)
                .yHeadRot(fork.nextInt(360) - 180)
                .previous(base)
                .forceStateResync(fork.chance(3))
                .requiresPrecisePosition(fork.chance(2))
                .wasRiding(fork.chance(4))
                .deltaMovement(new Vec3(fork.nextInt(20) - 10, fork.nextInt(20) - 10, fork.nextInt(20) - 10).scale(0.01d))
                .trackDelta(fork.chance(50))
                .arrow(fork.chance(5))
                .hurtingProjectile(fork.chance(5))
                .itemEntity(fork.chance(10))
                .verticalCollision(fork.chance(20))
                .horizontalCollision(fork.chance(20));
            if (fork.chance(40)) {
                in.dirty(List.of(new SynchedEntityData.DirtyValue(
                    new SynchedEntityData.DataValue<>(2, EntityDataSerializers.INT, fork.nextInt(20)), index)));
            }
            final TrackingInput input = in.build();
            final TrackingUpdate update = TrackingPlanner.plan(input);
            packets += update.packets().size();

            assertEquals(input.tickCount() + 1, update.next().tickCount(), "case " + index + ": the counter");
            assertEquals(input.entityId(), update.entityId(), "case " + index + ": the entity");
            assertEquals(input.capturedTick(), update.capturedTick(), "case " + index + ": the capture tick");

            final int dataPackets = count(update.packets(), ClientboundSetEntityDataPacket.class);
            assertEquals(input.dirty() == null ? 0 : 1, dataPackets, "case " + index + ": one data packet at most");
            assertEquals(input.dirty() != null, update.sentData(), "case " + index + ": the data flag");

            final @Nullable ClientboundMoveEntityPacket handOver = first(update.packets(), ClientboundMoveEntityPacket.class);
            final @Nullable ClientboundEntityPositionSyncPacket sync =
                first(update.packets(), ClientboundEntityPositionSyncPacket.class);
            if (sync != null) {
                absolute++;
                assertTrue(sync.hasPosition() && sync.hasRotation(), "case " + index + ": absolute is absolute");
                assertEquals(input.position(), update.next().positionBase(),
                    "case " + index + ": an absolute sync moves the base");
            } else if (handOver == null) {
                assertEquals(input.previous().positionBase(), update.next().positionBase(),
                    "case " + index + ": a tick without a relative move must not move the base");
            } else if (handOver.hasPosition()) {
                withPosition++;
                assertEquals(input.position(), update.next().positionBase(),
                    "case " + index + ": the base follows the position that was sent");
                final Vec3 decoded = decode(handOver.getPositionDelta(), input.previous().positionBase());
                assertTrue(decoded.distanceToSqr(input.position()) <= 1.0e-6d,
                    "case " + index + ": the delta decodes to " + decoded + ", the entity is at " + input.position());
            } else {
                assertEquals(input.previous().positionBase(), update.next().positionBase(),
                    "case " + index + ": a rotation only packet must not move the base");
            }
            if (handOver != null && !handOver.hasRotation()) {
                assertEquals(input.previous().lastSentYRot(), update.next().lastSentYRot(),
                    "case " + index + ": a position only packet must not claim a rotation");
                assertEquals(input.previous().lastSentXRot(), update.next().lastSentXRot(),
                    "case " + index + ": a position only packet must not claim a pitch");
            }
        }
        assertTrue(packets > 10_000L, "the gate must actually produce packets, got " + packets);
        assertTrue(withPosition > 1_000, "plenty of cases must send a position, got " + withPosition);
        assertTrue(absolute > 100, "some cases must fall back to an absolute sync, got " + absolute);
        System.out.println(String.format(Locale.ROOT,
            "[tuff-tracking] planner: 10000 states, %d packet(s), %d with a position, %d absolute, 0 violations",
            packets, withPosition, absolute));
    }

    /**
     * Decodes a delta against a base and returns the position the client ends up at.
     *
     * @param delta encoded delta
     * @param base  base the client holds
     * @return the decoded position
     */
    private static Vec3 decode(final VecDelta delta, final Vec3 base) {
        final VecDeltaCodec codec = new VecDeltaCodec();
        codec.setBase(base);
        return delta.decode(codec).endPosition();
    }

    private static int count(final List<TrackingUpdate.Delivery> packets, final Class<?> type) {
        int found = 0;
        for (final TrackingUpdate.Delivery delivery : packets) {
            if (type.isInstance(delivery.packet())) {
                found++;
            }
        }
        return found;
    }

    @SuppressWarnings("unchecked")
    private static <T> @Nullable T first(final List<TrackingUpdate.Delivery> packets, final Class<?> type) {
        for (final TrackingUpdate.Delivery delivery : packets) {
            if (type.isInstance(delivery.packet())) {
                return (T) delivery.packet();
            }
        }
        return null;
    }

    /**
     * A capture with the defaults of a living entity standing still.
     *
     * <p>A mutable builder in a test is fine because nothing here crosses a thread: it exists so a case
     * says only the field it is about.
     */
    private static final class In {

        private long tick;
        private int tickCount;
        private boolean intervalDue = true;
        private boolean forceStateResync;
        private boolean needsSync;
        private Vec3 position = Vec3.ZERO;
        private float yRot;
        private float xRot;
        private float yHeadRot;
        private boolean onGround = true;
        private Vec3 deltaMovement = Vec3.ZERO;
        private Vec3 lastSentMovement = Vec3.ZERO;
        private @Nullable List<SynchedEntityData.DirtyValue> dirty;
        private boolean trackDelta;
        private boolean arrow;
        private boolean hurtingProjectile;
        private double accelerationPower = 0.1d;
        private boolean fallFlying;
        private boolean itemEntity;
        private boolean verticalCollision;
        private boolean horizontalCollision;
        private boolean requiresPrecisePosition;
        private Vec3 base = Vec3.ZERO;
        private byte lastSentYRot;
        private byte lastSentXRot;
        private byte lastSentYHeadRot;
        private boolean wasRiding;
        private boolean wasOnGround = true;
        private int teleportDelay;

        In tickCount(final int value) {
            this.tickCount = value;
            return this;
        }

        In intervalDue(final boolean value) {
            this.intervalDue = value;
            return this;
        }

        In position(final Vec3 value) {
            this.position = value;
            return this;
        }

        In position(final double x, final double y, final double z) {
            return this.position(new Vec3(x, y, z));
        }

        In yRot(final float value) {
            this.yRot = value;
            return this;
        }

        In xRot(final float value) {
            this.xRot = value;
            return this;
        }

        In yHeadRot(final float value) {
            this.yHeadRot = value;
            return this;
        }

        In deltaMovement(final Vec3 value) {
            this.deltaMovement = value;
            return this;
        }

        In dirty(final List<SynchedEntityData.DirtyValue> value) {
            this.dirty = value;
            return this;
        }

        In trackDelta(final boolean value) {
            this.trackDelta = value;
            return this;
        }

        In lastSentMovement(final Vec3 value) {
            this.lastSentMovement = value;
            return this;
        }

        In arrow(final boolean value) {
            this.arrow = value;
            return this;
        }

        In hurtingProjectile(final boolean value) {
            this.hurtingProjectile = value;
            return this;
        }

        In accelerationPower(final double value) {
            this.accelerationPower = value;
            return this;
        }

        In requiresPrecisePosition(final boolean value) {
            this.requiresPrecisePosition = value;
            return this;
        }

        In itemEntity(final boolean value) {
            this.itemEntity = value;
            return this;
        }

        In verticalCollision(final boolean value) {
            this.verticalCollision = value;
            return this;
        }

        In horizontalCollision(final boolean value) {
            this.horizontalCollision = value;
            return this;
        }

        In forceStateResync(final boolean value) {
            this.forceStateResync = value;
            return this;
        }

        In wasRiding(final boolean value) {
            this.wasRiding = value;
            return this;
        }

        In previous(final Vec3 positionBase) {
            this.base = positionBase;
            this.wasOnGround = this.onGround;
            return this;
        }

        /**
         * Builds the capture.
         *
         * @return the capture
         */
        TrackingInput build() {
            return new TrackingInput(
                this.tick,
                7,
                0L,
                this.tickCount,
                this.intervalDue,
                this.forceStateResync,
                this.needsSync,
                this.position,
                this.yRot,
                this.xRot,
                this.yHeadRot,
                this.onGround,
                PositionPath.of(this.position),
                this.deltaMovement,
                this.dirty,
                this.trackDelta,
                this.arrow,
                this.hurtingProjectile,
                this.accelerationPower,
                this.fallFlying,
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
    }
}
