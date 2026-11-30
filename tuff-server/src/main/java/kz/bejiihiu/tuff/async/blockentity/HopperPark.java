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
 *       loop fails. Again no item moves.</li>
 * </ul>
 *
 * <p>Everything that could make vanilla do work instead is refused before the park is entered, and the
 * same check runs again on every parked tick because a plugin or a config reload can change it while
 * hoppers sleep: a cooldown, a hopper switched off by redstone, a loot table that {@code getFullState}
 * would unpack, a plugin listening for the container search, a destination that is an entity container
 * or a composter, and a {@code hopper-check} above one - that last one makes vanilla put the hopper to
 * sleep on its own cooldown, and a park would move the tick at which it looks again.
 *
 * <h2>What wakes a parked hopper</h2>
 *
 * <p>The region keeps the positions whose contents or block changed in the current tick
 * ({@link #noteChange}, rotated by {@link #endTick}), and a parked hopper asks about four: its own, the
 * destination (or source), the other half of a connected chest, and its own slots re-read. A mutation
 * that goes through {@code setChanged} - a hopper pushing or pulling, a player moving an item in a menu,
 * a loot table being unpacked - lands in the change list; a mutation that does not - a plugin calling
 * {@code Container#setItem} or the Bukkit inventory view, which is how a sorting plugin writes - does
 * not, which is why the slot state itself is re-read on every parked tick. An item dropped into the
 * hopper block wakes it from {@code entityInside} instead, before the hopper's own tick would run.
 *
 * <p>A parked tick writes exactly the two fields vanilla writes on a tick where nothing moves: the
 * cooldown is reset to zero and {@code tickedGameTime} moves to now. That second one matters because
 * {@code tryMoveInItem} compares a receiver's tick time against the pusher's to give a receiver that
 * already ticked this game tick one tick less cooldown, so a frozen value would shift every transfer
 * into a sleeping hopper by one tick - and the answer has to be vanilla's at any ticker order, not just
 * when the receiver happens to tick after the pusher.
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
     * comparator never told. Called from the two places a hopper resolves a container, so a dropper or a
     * crafter - which share {@code getContainerAt} - keeps its own behaviour.
     *
     * @param level level the container is in
     * @param pos   position of the container
     * @param state block state at that position
     * @return {@code true} when the container is not this region's
     */
    public static boolean outsideRegion(final Level level, final BlockPos pos, final BlockState state) {
        if (owned(level, pos, state)) {
            return false;
        }
        HopperParkMetrics.refusedPosition();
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
        final long now = level.getRedstoneGameTime();
        hopper.tuff$parkState = kind;
        hopper.tuff$parkStamp = now;
        hopper.tuff$idleTick(now);
        HopperParkMetrics.park(kind);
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
        final WakeReason watched = kind == PARKED_EMPTY ? WakeReason.SOURCE : WakeReason.DESTINATION;
        if (data.tuff$changedBlockEntity(watchedPosition(pos, state, kind))) {
            return wake(hopper, watched);
        }
        if (data.tuff$changedBlockEntity(hopper.tuff$parkWatch)) {
            // the other half of a double chest: hopperPull marks only the half it took from
            return wake(hopper, watched);
        }
        if (unparkable(level, hopper)) {
            return wake(hopper, WakeReason.RULES);
        }
        if (HopperBlockEntity.getFullState(hopper) != (kind == PARKED_FULL ? HopperBlockEntity.HOPPER_IS_FULL : HopperBlockEntity.HOPPER_EMPTY)) {
            // the slots moved without anybody telling us: a plugin writing through Container#setItem or the
            // Bukkit inventory view does not call setChanged, so the state is re-read every parked tick
            return wake(hopper, WakeReason.CONTENTS);
        }
        hopper.tuff$parkStamp = now;
        hopper.tuff$idleTick(now);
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
        if (unparkable(level, hopper)) {
            return TICKING;
        }
        final int fullState = HopperBlockEntity.getFullState(hopper);
        if (fullState == HopperBlockEntity.HOPPER_IS_FULL) {
            return classifyFull(level, pos, state, hopper);
        }
        if (fullState == HopperBlockEntity.HOPPER_EMPTY) {
            return classifyEmpty(level, pos, hopper);
        }
        return TICKING;
    }

    /**
     * Answers whether something outside the slots makes a park unsafe, re-checked on every parked tick
     * because a plugin or a config reload can change it while hoppers sleep.
     *
     * @param level  level of the hopper
     * @param hopper the hopper
     * @return {@code true} when the hopper must not sleep
     */
    private static boolean unparkable(final Level level, final HopperBlockEntity hopper) {
        // getFullState unpacks the table, which would rewrite the whole inventory behind our back
        if (hopper.getLootTable() != null) {
            return true;
        }
        // with an interval above one vanilla already puts the hopper to sleep on its own cooldown, and a
        // park would move the tick at which it looks again
        if (level.spigotConfig.hopperCheck > 1) {
            return true;
        }
        // a plugin may hand vanilla a container that is not the block at that position, and vanilla sends
        // that event on every tick a hopper looks for a container
        return HopperInventorySearchEvent.getHandlerList().getRegisteredListeners().length != 0;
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
        hopper.tuff$parkWatch = partnerOf(destination, destinationState, pos);
        return PARKED_FULL;
    }

    private static byte classifyEmpty(final Level level, final BlockPos pos, final HopperBlockEntity hopper) {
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
        hopper.tuff$parkWatch = partnerOf(source, sourceState, pos);
        return PARKED_EMPTY;
    }

    /**
     * Returns the second position a parked hopper has to watch: the other half of a connected chest, or
     * its own position when the container cannot be paired.
     *
     * @param container position of the container
     * @param state     block state of the container
     * @param own       position of the hopper
     * @return the extra position to watch, as a packed long
     */
    private static long partnerOf(final BlockPos container, final BlockState state, final BlockPos own) {
        if (state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            return ChestBlock.getConnectedBlockPos(container, state).asLong();
        }
        return own.asLong();
    }

    private static long watchedPosition(final BlockPos pos, final BlockState state, final byte kind) {
        if (kind == PARKED_EMPTY) {
            return BlockPos.asLong(pos.getX(), pos.getY() + 1, pos.getZ());
        }
        final Direction facing = state.getValue(HopperBlock.FACING);
        return BlockPos.asLong(pos.getX() + facing.getStepX(), pos.getY() + facing.getStepY(), pos.getZ() + facing.getStepZ());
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
