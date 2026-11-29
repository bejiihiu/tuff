package kz.bejiihiu.tuff.async.blockentity;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import kz.bejiihiu.tuff.async.blockentity.HopperParkMetrics.WakeReason;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.Container;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bukkit.event.inventory.HopperInventorySearchEvent;

/**
 * The park of a hopper whose next tick is a provable no-op, and the rule that keeps a hopper out of
 * another region's containers.
 *
 * <p>Vanilla's hopper tick is cheap only because Paper already splits it: a hopper reports whether it
 * is empty, partially full or full, and a full hopper with a full destination never reaches the pull
 * half. What is left costs a container lookup and a slot scan per hopper per tick, forever, on farms
 * where nothing happens for minutes at a time. {@link #skipTick} proves that the <em>whole</em> tick is
 * a no-op and lets the ticker body return before it touches the world.
 *
 * <h2>Why a parked hopper equals vanilla</h2>
 *
 * <p>Both parks are decided by walking the same conditions vanilla walks, in the same order, over the
 * same reads, and only then skipping the body that would have walked them again:
 *
 * <ul>
 *   <li>{@link #PARKED_FULL}: every slot holds a full stack, so vanilla calls {@code ejectItems};
 *       the destination is a block entity container and {@code isFullContainer} says full, so
 *       {@code ejectItems} returns {@code false}; the empty hopper branch of the pull is not reached
 *       because the hopper is full. Vanilla reads both inventories and writes nothing: no
 *       {@code setChanged}, no comparator update, no event.</li>
 *   <li>{@link #PARKED_EMPTY}: no slot holds anything, so vanilla does not eject; it does pull, and
 *       the container above is a block entity container with no items in it, so every slot of the pull
 *       loop fails. Again nothing is written.</li>
 * </ul>
 *
 * <p>Everything that could make vanilla do work instead is refused before the park is entered: a
 * cooldown, a hopper switched off by redstone, a loot table that {@code getFullState} would unpack, a
 * plugin listening for the container search, a destination that is an entity container or a
 * composter, and a {@code hopper-check} above one - that last one makes vanilla put the hopper to sleep
 * on its own cooldown, and a park would move the tick at which it looks again.
 *
 * <h2>What wakes a parked hopper</h2>
 *
 * <p>The region keeps the positions whose contents or block changed in the current tick
 * ({@link #noteChange}, cleared by {@link #endTick}), and a parked hopper asks about the three
 * positions it depends on: its own, the destination and the source. Every inventory mutation in the
 * game funnels through {@code Level.blockEntityChanged} - a hopper pushing or pulling, a player moving
 * an item in a menu, a double chest writing both halves, a loot table being unpacked - so there is no
 * mutation that can miss this. An item dropped into the hopper block wakes it from {@code entityInside}
 * instead, before the hopper's own tick would run.
 *
 * <p>Two values do not match vanilla afterwards and neither is observable: {@code cooldownTime} stops
 * counting down (it only matters as "above zero", and both paths agree there) and
 * {@code tickedGameTime} stops advancing. The second one is the trap: {@code tryMoveInItem} compares
 * the receiver's {@code tickedGameTime} against the pusher's to give a receiver that already ticked
 * this game tick one tick less cooldown. A frozen receiver would lose that tick forever, so
 * {@link #tickTime} answers "now" for a parked hopper - which is exactly what vanilla would have
 * written on every tick the hopper slept through.
 */
public final class HopperPark {

    /**
     * The hopper runs its vanilla tick.
     */
    public static final byte TICKING = 0;

    /**
     * Every slot is a full stack and the destination is full.
     */
    public static final byte PARKED_FULL = 1;

    /**
     * The hopper and the container above it are both empty.
     */
    public static final byte PARKED_EMPTY = 2;

    static Ownership ownership = TickThread::isTickThreadFor;

    private static final Logger LOGGER = LogManager.getLogger("Tuff/BlockEntities");

    /**
     * Region ownership, as the live server answers it: is this position in the region that is ticking
     * right now.
     *
     * <p>The harness points this at its own world, because a test thread is not a region and the real
     * answer there is "nobody owns anything". Nothing on a server writes this field.
     */
    @FunctionalInterface
    public interface Ownership {

        /**
         * Answers whether the ticking region owns a position.
         *
         * @param level level the position is in
         * @param pos   position to check
         * @return {@code true} when the current region owns it
         */
        boolean owns(Level level, BlockPos pos);
    }

    private HopperPark() {
    }

    /**
     * Decides whether this tick of this hopper is a no-op and can be skipped.
     *
     * <p>Called from the top of the hopper's tick body, before the cooldown moves.
     *
     * @param level  level of the hopper
     * @param pos    position of the hopper
     * @param state  block state of the hopper, refetched by the ticker for this tick
     * @param hopper the hopper
     * @return {@code true} when the caller should return without running the vanilla body
     */
    public static boolean skipTick(final Level level, final BlockPos pos, final BlockState state, final HopperBlockEntity hopper) {
        try {
            return decide(level, pos, state, hopper);
        } catch (final Throwable failure) {
            // a block entity ticker that throws loses the block entity with everything inside it, so a
            // bug in here has to cost one vanilla tick, not a hopper
            hopper.tuff$parkState = TICKING;
            HopperParkMetrics.failed(failure);
            return false;
        }
    }

    /**
     * Wakes a hopper because an item landed in it. The hopper runs its vanilla tick in this same tick.
     *
     * @param hopper the hopper
     */
    public static void wake(final HopperBlockEntity hopper) {
        if (hopper.tuff$parkState != TICKING) {
            hopper.tuff$parkState = TICKING;
            HopperParkMetrics.woke(WakeReason.ITEM_ENTERED);
        }
    }

    /**
     * Answers whether a container at this position belongs to another region, and counts the refusal.
     *
     * <p>A hopper that gets {@code true} must not read that container: the block entity behind it lives
     * in another region's chunk and its slots would be mutated from this thread, with the other region's
     * comparator never told.
     *
     * @param level level the container is in
     * @param pos   position of the container
     * @param state block state at that position
     * @return {@code true} when the container is not this region's
     */
    public static boolean foreignContainer(final Level level, final BlockPos pos, final BlockState state) {
        if (owned(level, pos, state)) {
            return false;
        }
        HopperParkMetrics.foreignContainer();
        return true;
    }

    /**
     * Records that a position changed this tick, so the hoppers parked on it wake up.
     *
     * <p>Called for both halves of a change: the contents of a block entity and the block state of a
     * position. Off a region thread there is nobody to wake, so it does nothing.
     *
     * @param level level the position is in
     * @param pos   position that changed
     */
    public static void noteChange(final Level level, final BlockPos pos) {
        final RegionizedWorldData data = level.getCurrentWorldData();
        if (data != null) {
            data.tuff$noteBlockEntityChange(pos.asLong());
        }
    }

    /**
     * Forgets the changes of the tick that just ended, keeping them visible for one more tick so a hopper
     * that already had its turn still wakes.
     *
     * @param data region data of the level that ticked
     */
    public static void endTick(final RegionizedWorldData data) {
        data.tuff$rotateBlockEntityChanges();
    }

    /**
     * Answers what {@code tryMoveInItem} should compare for a hopper: its own tick time, or "now" for a
     * hopper that stopped writing it.
     *
     * @param hopper the hopper, receiver or pusher
     * @param level  level of the hopper
     * @return the tick time vanilla would have written
     */
    public static long tickTime(final HopperBlockEntity hopper, final Level level) {
        return hopper.tuff$parkState == TICKING ? hopper.tuff$tickedGameTime() : level.getRedstoneGameTime();
    }

    private static boolean decide(final Level level, final BlockPos pos, final BlockState state, final HopperBlockEntity hopper) {
        if (level.isClientSide()) {
            return false;
        }
        final RegionizedWorldData data = level.getCurrentWorldData();
        if (data == null) {
            // no region data on this thread means nowhere to watch changes, so park nothing
            return false;
        }
        if (hopper.tuff$parkState != TICKING) {
            return stillParked(level, pos, state, hopper, data);
        }
        final byte kind = classify(level, pos, state, hopper);
        if (kind == TICKING) {
            return false;
        }
        hopper.tuff$parkState = kind;
        hopper.tuff$parkStamp = level.getRedstoneGameTime();
        HopperParkMetrics.park();
        return true;
    }

    private static boolean stillParked(
        final Level level,
        final BlockPos pos,
        final BlockState state,
        final HopperBlockEntity hopper,
        final RegionizedWorldData data
    ) {
        final byte kind = hopper.tuff$parkState;
        final long now = level.getRedstoneGameTime();
        if (now - hopper.tuff$parkStamp > 1L) {
            // the hopper was not ticked for a whole region tick - its chunk stopped ticking, or the
            // region was rebuilt - so whatever it slept through is not in the change list any more
            return wake(hopper, WakeReason.TICK_GAP);
        }
        if (hopper.cooldownTime > 0) {
            return wake(hopper, WakeReason.COOLDOWN);
        }
        if (!state.getValue(HopperBlock.ENABLED)) {
            return wake(hopper, WakeReason.DISABLED);
        }
        if (data.tuff$changedBlockEntity(pos.asLong())) {
            return wake(hopper, WakeReason.OWN);
        }
        if (kind == PARKED_EMPTY) {
            if (data.tuff$changedBlockEntity(BlockPos.asLong(pos.getX(), pos.getY() + 1, pos.getZ()))) {
                return wake(hopper, WakeReason.SOURCE);
            }
        } else {
            final Direction facing = state.getValue(HopperBlock.FACING);
            if (data.tuff$changedBlockEntity(
                BlockPos.asLong(pos.getX() + facing.getStepX(), pos.getY() + facing.getStepY(), pos.getZ() + facing.getStepZ())
            )) {
                return wake(hopper, WakeReason.DESTINATION);
            }
        }
        hopper.tuff$parkStamp = now;
        HopperParkMetrics.parkedTick(kind);
        return true;
    }

    private static boolean wake(final HopperBlockEntity hopper, final WakeReason reason) {
        hopper.tuff$parkState = TICKING;
        HopperParkMetrics.woke(reason);
        return false;
    }

    private static byte classify(final Level level, final BlockPos pos, final BlockState state, final HopperBlockEntity hopper) {
        if (hopper.cooldownTime > 0 || !state.getValue(HopperBlock.ENABLED)) {
            return TICKING;
        }
        if (level.spigotConfig.hopperCheck > 1) {
            return TICKING;
        }
        if (hopper.getLootTable() != null) {
            // getFullState unpacks the table, which rewrites the whole inventory behind our back
            return TICKING;
        }
        if (HopperInventorySearchEvent.getHandlerList().getRegisteredListeners().length != 0) {
            // a plugin may hand vanilla a container that is not the block at that position
            return TICKING;
        }
        final int fullState = HopperBlockEntity.getFullState(hopper);
        if (fullState == HopperBlockEntity.HOPPER_IS_FULL) {
            return classifyFull(level, pos, state, hopper);
        }
        if (fullState == HopperBlockEntity.HOPPER_EMPTY) {
            return classifyEmpty(level, pos);
        }
        return TICKING;
    }

    private static byte classifyFull(final Level level, final BlockPos pos, final BlockState state, final HopperBlockEntity hopper) {
        final Direction facing = state.getValue(HopperBlock.FACING);
        final BlockPos destination = pos.relative(facing);
        final BlockState destinationState = level.getBlockState(destination);
        if (!destinationState.hasBlockEntity()) {
            // an entity container, a composter or a block that is not a container at all: vanilla still
            // reads it, and one of those reads pulls an entity list and the level random
            return TICKING;
        }
        if (!owned(level, destination, destinationState)) {
            return TICKING;
        }
        final Container container = HopperBlockEntity.getBlockContainer(level, destination, destinationState);
        if (container == null || !HopperBlockEntity.isFullContainer(container, facing.getOpposite())) {
            return TICKING;
        }
        return PARKED_FULL;
    }

    private static byte classifyEmpty(final Level level, final BlockPos pos) {
        final BlockPos source = pos.above();
        final BlockState sourceState = level.getBlockState(source);
        if (!sourceState.hasBlockEntity()) {
            // a hopper over air reads nearby item entities every tick, and an item above the lid never
            // calls entityInside, so that hopper has to keep ticking
            return TICKING;
        }
        if (!owned(level, source, sourceState)) {
            return TICKING;
        }
        final Container container = HopperBlockEntity.getBlockContainer(level, source, sourceState);
        if (container == null || !container.isEmpty()) {
            return TICKING;
        }
        return PARKED_EMPTY;
    }

    private static boolean owned(final Level level, final BlockPos pos, final BlockState state) {
        if (!ownership.owns(level, pos)) {
            return false;
        }
        // a chest half is read through its partner, which is a second block entity in its own chunk
        return !(state.getBlock() instanceof ChestBlock)
            || state.getValue(ChestBlock.TYPE) == ChestType.SINGLE
            || ownership.owns(level, ChestBlock.getConnectedBlockPos(pos, state));
    }

    static void logFailure(final Throwable failure) {
        LOGGER.warn("Tuff block entities: the hopper park hook threw, that hopper stays on the vanilla path", failure);
    }
}
