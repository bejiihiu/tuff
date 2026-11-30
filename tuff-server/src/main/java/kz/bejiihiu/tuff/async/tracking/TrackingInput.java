package kz.bejiihiu.tuff.async.tracking;

import java.util.List;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Everything one tracked entity needs for one tick, copied out of the region.
 *
 * <p>This is the whole boundary between the thread that owns the entity and the compute worker that
 * decides what the entity's viewers must be told. Every component is either a value, an immutable
 * object or a copy: {@link Vec3} and {@link PositionPath} are immutable records, and the synched data
 * values have already been copied by {@link SynchedEntityData#peekDirty()} (the serializer copies on
 * {@code DataValue.create}). Nothing in here is reachable from a worker afterwards.
 *
 * <p>The fields are exactly the ones vanilla's send block reads, in the order it reads them, so the
 * planner can be a transcription rather than an interpretation. {@link Previous} holds the state the
 * block writes: it is both the input of the next decision and the value the region adopts once the
 * packet actually left.
 *
 * <p>Only the branch that is safe to move is described here: a tracked entity with viewers that is
 * not a passenger, not a {@code NewMinecartBehavior} minecart, not an item frame and has no pending
 * attribute sync. Those cases are refused before a capture is ever taken, and they run vanilla's own
 * block on the region.
 *
 * @param capturedTick            game time of the region when the capture was taken
 * @param entityId                network id of the entity
 * @param resyncSeq               how many times a new viewer asked for a full resync
 * @param tickCount               the entity's update counter after the {@code syncPosition} advance
 * @param intervalDue             whether the entity's update interval wants a send on this tick
 * @param forceStateResync        whether a new viewer needs the full state again
 * @param needsSync               whether the entity asked for a sync
 * @param position                the {@code Entity.trackingPosition()} of this tick
 * @param yRot                    body yaw in degrees, unpacked
 * @param xRot                    pitch in degrees, unpacked
 * @param yHeadRot                head yaw in degrees, unpacked
 * @param onGround                whether the entity is on the ground
 * @param positionPath            interpolation path of this tick, already copied
 * @param deltaMovement           the entity's movement vector
 * @param dirty                   synched values to send, or {@code null} when nothing changed
 * @param trackDelta              whether movement is tracked as a delta every interval
 * @param arrow                   whether the entity is an arrow, which always sends its position
 * @param hurtingProjectile       whether the motion packet travels with a projectile power packet
 * @param accelerationPower       acceleration power of that projectile, ignored otherwise
 * @param fallFlying              whether a living entity is gliding, which also syncs movement
 * @param itemEntity              whether the entity is an item, which has a precision fallback
 * @param verticalCollision       whether the entity collided vertically this tick
 * @param horizontalCollision     whether the entity collided horizontally this tick
 * @param requiresPrecisePosition whether the entity demands an absolute position sync
 * @param previous                state vanilla would have read at the top of the send block
 */
public record TrackingInput(
    long capturedTick,
    int entityId,
    long resyncSeq,
    int tickCount,
    boolean intervalDue,
    boolean forceStateResync,
    boolean needsSync,
    Vec3 position,
    float yRot,
    float xRot,
    float yHeadRot,
    boolean onGround,
    PositionPath positionPath,
    Vec3 deltaMovement,
    @Nullable List<SynchedEntityData.DirtyValue> dirty,
    boolean trackDelta,
    boolean arrow,
    boolean hurtingProjectile,
    double accelerationPower,
    boolean fallFlying,
    boolean itemEntity,
    boolean verticalCollision,
    boolean horizontalCollision,
    boolean requiresPrecisePosition,
    Previous previous
) {

    /**
     * The part of a tracker's state that the send block reads and writes.
     *
     * <p>Copied into the capture so the planner never sees a live field, and written back by the
     * region only after the packets of the plan were handed to the connections.
     *
     * @param lastSentYRot       last body yaw sent, packed
     * @param lastSentXRot       last pitch sent, packed
     * @param lastSentYHeadRot   last head yaw sent, packed
     * @param lastSentMovement   last movement vector sent
     * @param positionBase       base of the relative position codec, the position the client believes
     * @param teleportDelay      ticks since the last absolute position sync
     * @param wasRiding          whether the entity was a passenger when last sent
     * @param wasOnGround        whether the entity was on the ground when last sent
     */
    public record Previous(
        byte lastSentYRot,
        byte lastSentXRot,
        byte lastSentYHeadRot,
        Vec3 lastSentMovement,
        Vec3 positionBase,
        int teleportDelay,
        boolean wasRiding,
        boolean wasOnGround
    ) {
    }
}
