package kz.bejiihiu.tuff.async.tracking;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundProjectilePowerPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.MovementPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * The send block of a tracked entity, as a pure function.
 *
 * <p>This is a transcription of {@code ServerEntity.sendChanges} from the decision down to the head
 * rotation, minus the branches that cannot leave the region (passengers, new minecarts, item frames,
 * attribute sync). It reads {@link TrackingInput} and returns the packets vanilla would have handed to
 * the synchronizer, plus the state that becomes true afterwards.
 *
 * <p>Nothing here touches a live object: the position codec is a fresh instance bound to the captured
 * base, the interpolation path is already a copy, the data values are copies, and every packet class
 * used takes primitives only. That is what makes it safe to run on a worker, and what the parity gate
 * compares against the same function called on the region.
 *
 * <p>The one thing to keep in mind when editing: the order of the emitted packets is the wire order,
 * and the state is adopted by the region only after the region actually sent them.
 */
public final class TrackingPlanner {

    /**
     * Squared distance below which a position is considered unchanged, as vanilla measures it.
     */
    private static final double POSITION_EPSILON = 7.62939453125E-6D;

    /**
     * Squared movement below which a motion packet is not worth sending.
     */
    private static final double MOVEMENT_EPSILON = 1.0E-7D;

    /**
     * How often an idle entity still has to send its position, in ticks.
     */
    private static final int FORCED_POS_UPDATE_PERIOD = 60;

    /**
     * How many ticks without an absolute sync make one mandatory, as vanilla's teleport delay.
     */
    private static final int FORCED_TELEPORT_PERIOD = 400;

    private TrackingPlanner() {
    }

    /**
     * Decides what one tracked entity sends this tick.
     *
     * @param input captured state of the entity
     * @return the packets and the state to adopt, never {@code null}
     */
    public static TrackingUpdate plan(final TrackingInput input) {
        final TrackingInput.Previous previous = input.previous();
        final byte yRot = Mth.packDegrees(input.yRot());
        final byte xRot = Mth.packDegrees(input.xRot());
        final int entityId = input.entityId();

        if (!input.forceStateResync() && !input.needsSync() && !input.intervalDue() && input.dirty() == null) {
            // nothing moved and nothing changed: vanilla only advances the counter
            return new TrackingUpdate(
                input.capturedTick(),
                entityId,
                input.tickCount(),
                List.of(),
                false,
                null,
                new TrackingUpdate.NextState(
                    previous.lastSentYRot(),
                    previous.lastSentXRot(),
                    previous.lastSentYHeadRot(),
                    previous.lastSentMovement(),
                    previous.positionBase(),
                    input.tickCount() + 1,
                    previous.teleportDelay(),
                    previous.wasRiding(),
                    previous.wasOnGround()
                )
            );
        }

        final List<TrackingUpdate.Delivery> packets = new ArrayList<>(4);
        final boolean shouldSendRotation = Math.abs(yRot - previous.lastSentYRot()) >= 1
            || Math.abs(xRot - previous.lastSentXRot()) >= 1;

        final Move move;
        if (input.arrow()) {
            // arrows always send the position, the client cannot extrapolate them
            move = movePacket(input, previous, previous.teleportDelay() + 1, previous.wasOnGround(), yRot, xRot, true, true);
        } else {
            // Paper start - reduce allocation of Vec3 here, exactly as the region does
            final Vec3 base = previous.positionBase();
            final double dx = input.position().x - base.x;
            final double dy = input.position().y - base.y;
            final double dz = input.position().z - base.z;
            final boolean positionChanged = dx * dx + dy * dy + dz * dz >= POSITION_EPSILON;
            // Paper end
            final boolean shouldSendPosition = positionChanged || input.tickCount() % FORCED_POS_UPDATE_PERIOD == 0;
            move = movePacket(
                input, previous, previous.teleportDelay() + 1, previous.wasOnGround(), yRot, xRot, shouldSendPosition, shouldSendRotation);
        }

        Vec3 lastSentMovement = previous.lastSentMovement();
        if (input.needsSync() || input.trackDelta() || input.fallFlying()) {
            final Vec3 movement = input.deltaMovement();
            final double diff = movement.distanceToSqr(previous.lastSentMovement());
            if (diff > MOVEMENT_EPSILON || diff > 0.0D && movement.lengthSqr() == 0.0D) {
                lastSentMovement = movement;
                if (input.hurtingProjectile()) {
                    packets.add(new TrackingUpdate.Delivery(
                        new ClientboundBundlePacket(
                            List.of(
                                new ClientboundSetEntityMotionPacket(entityId, movement),
                                new ClientboundProjectilePowerPacket(entityId, input.accelerationPower())
                            )
                        ),
                        false
                    ));
                } else {
                    packets.add(new TrackingUpdate.Delivery(new ClientboundSetEntityMotionPacket(entityId, movement), false));
                }
            }
        }

        Vec3 positionBase = previous.positionBase();
        byte lastSentYRot = previous.lastSentYRot();
        byte lastSentXRot = previous.lastSentXRot();
        boolean sentData = false;
        final @Nullable List<SynchedEntityData.DirtyValue> dirty = input.dirty();
        if (move.packet() != null) {
            packets.add(new TrackingUpdate.Delivery(move.packet(), false));
            sentData = dirty != null;
            if (dirty != null) {
                packets.add(new TrackingUpdate.Delivery(new ClientboundSetEntityDataPacket(entityId, values(dirty)), true));
            }
            if (move.packet().hasPosition()) {
                positionBase = input.position();
            }
            if (move.packet().hasRotation()) {
                lastSentYRot = yRot;
                lastSentXRot = xRot;
            }
        } else if (dirty != null) {
            sentData = true;
            packets.add(new TrackingUpdate.Delivery(new ClientboundSetEntityDataPacket(entityId, values(dirty)), true));
        }

        byte lastSentYHeadRot = previous.lastSentYHeadRot();
        final byte yHeadRot = Mth.packDegrees(input.yHeadRot());
        if (Math.abs(yHeadRot - lastSentYHeadRot) >= 1) {
            packets.add(new TrackingUpdate.Delivery(new ClientboundRotateHeadPacket(entityId, yHeadRot), false));
            lastSentYHeadRot = yHeadRot;
        }

        return new TrackingUpdate(
            input.capturedTick(),
            entityId,
            input.tickCount(),
            List.copyOf(packets),
            sentData,
            dirty,
            new TrackingUpdate.NextState(
                lastSentYRot,
                lastSentXRot,
                lastSentYHeadRot,
                lastSentMovement,
                positionBase,
                input.tickCount() + 1,
                move.teleportDelay(),
                false,
                move.wasOnGround()
            )
        );
    }

    /**
     * Copies the captured values into the list the data packet carries.
     *
     * <p>{@code DataValue} is immutable and already holds a copy of the value, so the list is the only
     * new object here.
     *
     * @param dirty captured values
     * @return the values in the order the synched data produced them
     */
    private static List<SynchedEntityData.DataValue<?>> values(final List<SynchedEntityData.DirtyValue> dirty) {
        final List<SynchedEntityData.DataValue<?>> values = new ArrayList<>(dirty.size());
        for (final SynchedEntityData.DirtyValue value : dirty) {
            values.add(value.value());
        }
        return values;
    }

    /**
     * Builds the movement packet, or decides that no movement packet is needed.
     *
     * <p>Absolute position sync wins over everything: a fresh viewer, a precise position demand, a
     * teleport that waited too long, a ride and a change of the ground flag all force it, and it resets
     * the teleport delay. Otherwise the delta is encoded against the captured base and falls back to an
     * absolute sync when the delta does not fit into a short.
     *
     * @param input               captured state
     * @param previous            state vanilla reads here
     * @param teleportDelay       teleport delay already advanced by this tick
     * @param wasOnGround         ground flag the client believes
     * @param yRot                packed body yaw
     * @param xRot                packed pitch
     * @param shouldSendPosition  whether the position changed enough to be sent
     * @param shouldSendRotation  whether the rotation changed enough to be sent
     * @return the packet, the teleport delay and the ground flag to adopt
     */
    private static Move movePacket(
        final TrackingInput input,
        final TrackingInput.Previous previous,
        final int teleportDelay,
        final boolean wasOnGround,
        final byte yRot,
        final byte xRot,
        final boolean shouldSendPosition,
        final boolean shouldSendRotation
    ) {
        if (input.forceStateResync()
            || input.requiresPrecisePosition()
            || teleportDelay > FORCED_TELEPORT_PERIOD
            || previous.wasRiding()
            || wasOnGround != input.onGround()) {
            return new Move(sync(input), 0, input.onGround());
        }
        if (shouldSendPosition) {
            final @Nullable VecDelta encodedDelta = encode(previous.positionBase(), input.positionPath());
            if (encodedDelta == null || fullPrecisionRequired(input, input.positionPath().endPosition(), encodedDelta)) {
                return new Move(sync(input), teleportDelay, wasOnGround);
            }
            return new Move(
                shouldSendRotation
                    ? new ClientboundMoveEntityPacket.PosRot(input.entityId(), encodedDelta, yRot, xRot, input.onGround())
                    : new ClientboundMoveEntityPacket.Pos(input.entityId(), encodedDelta, input.onGround()),
                teleportDelay,
                wasOnGround
            );
        }
        return new Move(
            shouldSendRotation ? new ClientboundMoveEntityPacket.Rot(input.entityId(), yRot, xRot, input.onGround()) : null,
            teleportDelay,
            wasOnGround
        );
    }

    private static ClientboundEntityPositionSyncPacket sync(final TrackingInput input) {
        return new ClientboundEntityPositionSyncPacket(
            input.entityId(), input.positionPath(), input.yRot(), input.xRot(), input.onGround());
    }

    /**
     * Encodes one position path against a base, without keeping a codec anywhere.
     *
     * <p>{@link VecDeltaCodec} walks its own base from step to step while encoding a stepped path and
     * restores it before returning, so a throwaway instance is exactly as correct as the entity's own
     * codec and cannot leak a base into the region's.
     *
     * @param base base the client currently believes
     * @param path path to encode
     * @return the delta, or {@code null} when it does not fit
     */
    private static @Nullable VecDelta encode(final Vec3 base, final PositionPath path) {
        final VecDeltaCodec codec = new VecDeltaCodec();
        codec.setBase(base);
        return codec.tryEncode(path);
    }

    /**
     * Answers whether an item entity must be sent with full precision because of a collision.
     *
     * @param input captured state
     * @param pos   end position of the path
     * @param delta encoded delta
     * @return {@code true} when the relative encoding would misplace the entity
     */
    private static boolean fullPrecisionRequired(final TrackingInput input, final Vec3 pos, final VecDelta delta) {
        if (!input.itemEntity()) {
            return false;
        }
        if (input.verticalCollision()
            && (delta.hasDeltaX() && VecDeltaCodec.encodingPrecisionLoss(pos.x) != 0.0D
            || delta.hasDeltaZ() && VecDeltaCodec.encodingPrecisionLoss(pos.z) != 0.0D)) {
            return true;
        }
        return input.horizontalCollision()
            && (delta.hasDeltaX() && VecDeltaCodec.encodingPrecisionLoss(pos.z) != 0.0D
            || delta.hasDeltaZ() && VecDeltaCodec.encodingPrecisionLoss(pos.x) != 0.0D);
    }

    /**
     * The movement decision: a packet or no packet, and the two fields building it may reset.
     *
     * @param packet        the packet to send, or {@code null}
     * @param teleportDelay teleport delay to adopt
     * @param wasOnGround   ground flag to adopt
     */
    private record Move(
        @Nullable MovementPacket<ClientGamePacketListener> packet,
        int teleportDelay,
        boolean wasOnGround
    ) {
    }
}
