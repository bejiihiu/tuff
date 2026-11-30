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

/**
 * Vanilla's send block, copied by hand, as the reference the planner answers to.
 *
 * <p>This is a second transcription of {@code ServerEntity.sendChangesInline}, written from that method
 * and not from {@link TrackingPlanner}: the whole block is one flat method, {@code createMovePacket} and
 * {@code isFullPrecisionEncodingRequired} are inlined, vanilla's own locals keep their names, and the
 * mutation of {@code teleportDelay}/{@code wasOnGround}/{@code lastSent*} happens in place exactly where
 * vanilla does it. The point of the different shape is that a mistyped condition or a swapped pair of
 * statements in the planner shows up as a difference here instead of being copied over.
 *
 * <p>What it does not cover, because the feature never moves it: the passenger branch, the new minecart
 * branch, the attribute packet, map frames and the velocity event. Those stay on the region and can only
 * be checked against a live {@code ServerEntity}.
 *
 * <p>Do not refactor this into the planner, and do not "simplify" it: every difference it reports is
 * either a bug in the planner or a stale copy of vanilla, and the second is also a bug here.
 */
final class VanillaSendBlock {

    private VanillaSendBlock() {
    }

    /**
     * Runs vanilla's block for one tick.
     *
     * @param input the capture
     * @return the packets vanilla would have sent, in order, and the state it would adopt
     */
    static TrackingUpdate plan(final TrackingInput input) {
        final TrackingInput.Previous previous = input.previous();
        final List<TrackingUpdate.Delivery> sent = new ArrayList<>();
        final int entityId = input.entityId();

        byte lastSentYRot = previous.lastSentYRot();
        byte lastSentXRot = previous.lastSentXRot();
        byte lastSentYHeadRot = previous.lastSentYHeadRot();
        Vec3 lastSentMovement = previous.lastSentMovement();
        Vec3 base = previous.positionBase();
        int teleportDelay = previous.teleportDelay();
        boolean wasOnGround = previous.wasOnGround();
        boolean wasRiding = previous.wasRiding();
        int tickCount = input.tickCount();
        final Vec3 currentPosition = input.position();
        boolean sentData = false;

        if (input.forceStateResync() || input.needsSync() || input.intervalDue() || input.dirty() != null) {
            final byte yRotn = Mth.packDegrees(input.yRot());
            final byte xRotn = Mth.packDegrees(input.xRot());
            final boolean shouldSendRotation = Math.abs(yRotn - lastSentYRot) >= 1 || Math.abs(xRotn - lastSentXRot) >= 1;
            teleportDelay++;
            final PositionPath position = input.positionPath();
            MovementPacket<ClientGamePacketListener> packet;
            if (input.arrow()) {
                // createMovePacket(position, yRotn, xRotn, true, true)
                if (input.forceStateResync() || input.requiresPrecisePosition() || teleportDelay > 400 || previous.wasRiding()
                    || wasOnGround != input.onGround()) {
                    wasOnGround = input.onGround();
                    teleportDelay = 0;
                    packet = new ClientboundEntityPositionSyncPacket(entityId, position, input.yRot(), input.xRot(), input.onGround());
                } else {
                    final VecDeltaCodec codec = new VecDeltaCodec();
                    codec.setBase(base);
                    final VecDelta encodedDelta = codec.tryEncode(position);
                    if (encodedDelta == null || fullPrecisionRequired(input, position.endPosition(), encodedDelta)) {
                        packet = new ClientboundEntityPositionSyncPacket(entityId, position, input.yRot(), input.xRot(), input.onGround());
                    } else {
                        packet = new ClientboundMoveEntityPacket.PosRot(entityId, encodedDelta, yRotn, xRotn, input.onGround());
                    }
                }
            } else {
                // Paper start - reduce allocation of Vec3 here
                final Vec3 base2 = base;
                final double dx = currentPosition.x - base2.x;
                final double dy = currentPosition.y - base2.y;
                final double dz = currentPosition.z - base2.z;
                final boolean positionChanged = dx * dx + dy * dy + dz * dz >= 7.62939453125E-6D;
                // Paper end
                final boolean shouldSendPosition = positionChanged || tickCount % 60 == 0;
                // createMovePacket(position, yRotn, xRotn, shouldSendPosition, shouldSendRotation)
                if (input.forceStateResync() || input.requiresPrecisePosition() || teleportDelay > 400 || previous.wasRiding()
                    || wasOnGround != input.onGround()) {
                    wasOnGround = input.onGround();
                    teleportDelay = 0;
                    packet = new ClientboundEntityPositionSyncPacket(entityId, position, input.yRot(), input.xRot(), input.onGround());
                } else if (shouldSendPosition) {
                    final VecDeltaCodec codec = new VecDeltaCodec();
                    codec.setBase(base);
                    final VecDelta encodedDelta = codec.tryEncode(position);
                    if (encodedDelta == null || fullPrecisionRequired(input, position.endPosition(), encodedDelta)) {
                        packet = new ClientboundEntityPositionSyncPacket(entityId, position, input.yRot(), input.xRot(), input.onGround());
                    } else if (shouldSendRotation) {
                        packet = new ClientboundMoveEntityPacket.PosRot(entityId, encodedDelta, yRotn, xRotn, input.onGround());
                    } else {
                        packet = new ClientboundMoveEntityPacket.Pos(entityId, encodedDelta, input.onGround());
                    }
                } else if (shouldSendRotation) {
                    packet = new ClientboundMoveEntityPacket.Rot(entityId, yRotn, xRotn, input.onGround());
                } else {
                    packet = null;
                }
            }

            if (input.needsSync() || input.trackDelta() || input.fallFlying()) {
                final Vec3 movement = input.deltaMovement();
                final double diff = movement.distanceToSqr(lastSentMovement);
                if (diff > 1.0E-7 || diff > 0.0 && movement.lengthSqr() == 0.0) {
                    lastSentMovement = movement;
                    if (input.hurtingProjectile()) {
                        sent.add(new TrackingUpdate.Delivery(
                            new ClientboundBundlePacket(
                                List.of(
                                    new ClientboundSetEntityMotionPacket(entityId, lastSentMovement),
                                    new ClientboundProjectilePowerPacket(entityId, input.accelerationPower())
                                )
                            ),
                            false
                        ));
                    } else {
                        sent.add(new TrackingUpdate.Delivery(new ClientboundSetEntityMotionPacket(entityId, lastSentMovement), false));
                    }
                }
            }

            if (packet != null) {
                sent.add(new TrackingUpdate.Delivery(packet, false));
                final @org.jspecify.annotations.Nullable List<SynchedEntityData.DirtyValue> dirty = input.dirty();
                if (dirty != null) {
                    sentData = true;
                    sent.add(new TrackingUpdate.Delivery(new ClientboundSetEntityDataPacket(entityId, values(dirty)), true));
                }
                if (packet.hasPosition()) {
                    base = currentPosition;
                }
                if (packet.hasRotation()) {
                    lastSentYRot = yRotn;
                    lastSentXRot = xRotn;
                }
            } else {
                final @org.jspecify.annotations.Nullable List<SynchedEntityData.DirtyValue> dirty = input.dirty();
                if (dirty != null) {
                    sentData = true;
                    sent.add(new TrackingUpdate.Delivery(new ClientboundSetEntityDataPacket(entityId, values(dirty)), true));
                }
            }

            final byte yHeadRot = Mth.packDegrees(input.yHeadRot());
            if (Math.abs(yHeadRot - lastSentYHeadRot) >= 1) {
                sent.add(new TrackingUpdate.Delivery(new ClientboundRotateHeadPacket(entityId, yHeadRot), false));
                lastSentYHeadRot = yHeadRot;
            }
            // vanilla: the non-passenger branch always ends a ride
            wasRiding = false;
        }

        // vanilla again: the counter and the flags move whatever the block above did
        tickCount++;
        return new TrackingUpdate(
            input.capturedTick(),
            entityId,
            List.copyOf(sent),
            sentData ? input.dirty() : null,
            new TrackingUpdate.NextState(
                lastSentYRot,
                lastSentXRot,
                lastSentYHeadRot,
                lastSentMovement,
                base,
                tickCount,
                teleportDelay,
                wasRiding,
                wasOnGround
            )
        );
    }

    private static boolean fullPrecisionRequired(final TrackingInput input, final Vec3 pos, final VecDelta delta) {
        if (input.itemEntity()) {
            if (input.verticalCollision()
                && (delta.hasDeltaX() && VecDeltaCodec.encodingPrecisionLoss(pos.x) != 0.0D
                || delta.hasDeltaZ() && VecDeltaCodec.encodingPrecisionLoss(pos.z) != 0.0D)) {
                return true;
            }
            return input.horizontalCollision()
                && (delta.hasDeltaX() && VecDeltaCodec.encodingPrecisionLoss(pos.z) != 0.0D
                || delta.hasDeltaZ() && VecDeltaCodec.encodingPrecisionLoss(pos.x) != 0.0D);
        }
        return false;
    }

    private static List<SynchedEntityData.DataValue<?>> values(final List<SynchedEntityData.DirtyValue> dirty) {
        final List<SynchedEntityData.DataValue<?>> values = new ArrayList<>(dirty.size());
        for (final SynchedEntityData.DirtyValue value : dirty) {
            values.add(value.value());
        }
        return values;
    }
}
