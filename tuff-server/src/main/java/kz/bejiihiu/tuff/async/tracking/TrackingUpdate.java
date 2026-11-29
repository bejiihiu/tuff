package kz.bejiihiu.tuff.async.tracking;

import java.util.List;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * What a compute worker decided to send for one tracked entity, plus the state that goes with it.
 *
 * <p>Packets, not bytes. The network pipeline already encodes packets on the connection's event loop,
 * and the bytes are not shareable between players anyway: {@code ClientboundSetEntityDataPacket}
 * starts a {@code ThreadLocal} item obfuscation session and every component is encoded for the
 * connection's adventure locale. A worker that produced bytes would have to encode twice and would
 * have to know which player it is encoding for. Packet objects are immutable snapshot holders built
 * from primitives, so they can be handed to any number of connections as they are.
 *
 * <p>The order of {@link #packets()} is the order the client must see: position, motion, data, head,
 * exactly as the vanilla block emits them.
 *
 * @param capturedTick        game time of the capture this plan belongs to
 * @param entityId            network id the packets were built for
 * @param tickCountAtCapture  the entity's update counter at capture, the staleness key
 * @param packets             packet descriptors in wire order
 * @param sentData            whether a synched data packet is among them
 * @param sentDirty           the dirty values that packet carried, cleared when the plan is applied
 * @param next                state the region adopts after the packets left
 */
public record TrackingUpdate(
    long capturedTick,
    int entityId,
    int tickCountAtCapture,
    List<Delivery> packets,
    boolean sentData,
    @Nullable List<SynchedEntityData.DirtyValue> sentDirty,
    NextState next
) {

    /**
     * One packet and how it is delivered.
     *
     * <p>Vanilla sends moves and head rotations to the trackers only, and synched data to the trackers
     * and the entity itself when it is a player. Both facts come from the packet kind, so they travel
     * with the packet instead of being re-derived at send time.
     *
     * @param packet the packet to send
     * @param self   whether the entity itself receives it too
     */
    public record Delivery(Packet<? super ClientGamePacketListener> packet, boolean self) {
    }

    /**
     * The tracker state that becomes true once this plan is on the wire.
     *
     * <p>This is the reason the region must not touch its own fields while a plan is in flight: the
     * relative position codec's base and the last sent rotation describe what the client has, and moving
     * them for a plan that is dropped would make the next delta relative to a position the client never
     * received.
     *
     * @param lastSentYRot     body yaw now on the client
     * @param lastSentXRot     pitch now on the client
     * @param lastSentYHeadRot head yaw now on the client
     * @param lastSentMovement movement now on the client
     * @param positionBase     position the client now believes
     * @param tickCount        the update counter, already advanced by this tick
     * @param teleportDelay    ticks since the last absolute position sync
     * @param wasRiding        whether the entity was a passenger when this was sent
     * @param wasOnGround      whether the entity was on the ground when this was sent
     */
    public record NextState(
        byte lastSentYRot,
        byte lastSentXRot,
        byte lastSentYHeadRot,
        Vec3 lastSentMovement,
        Vec3 positionBase,
        int tickCount,
        int teleportDelay,
        boolean wasRiding,
        boolean wasOnGround
    ) {
    }
}
