package kz.bejiihiu.tuff.async.blockentity;

import io.papermc.paper.configuration.WorldConfiguration;
import io.papermc.paper.event.inventory.PaperInventoryMoveItemEvent;
import io.papermc.paper.event.inventory.PrepareHopperTransferEvent;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.event.inventory.HopperInventorySearchEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.jspecify.annotations.Nullable;

/**
 * One cluster's state machine: capture, submit, revalidate and apply one ordered log at a time.
 *
 * <p>The cluster is frozen while its plan is computed. On the tick its first member would run, the
 * plan's next offset is applied as a whole: every member's operations are in ticker order, so a hopper
 * that writes into another one is followed by the receiver reading that write in the same tick. The
 * other members then skip their bodies for that tick.
 *
 * <p>Before any offset is applied the fingerprint is checked: the per-position epochs of every read
 * position, the identity and order of every member, the redstone bit, the max stack, the config
 * values and the absence of a comparator or an observer. If anything moved, the rest of the plan is
 * dropped and the cluster runs vanilla. A partial item write can only happen after a precondition
 * passed, and every item operation carries the stack it expects, so a write that would overwrite an
 * unknown item is refused before it lands.
 */
final class ClusterState {

    private final RegionClusters owner;
    private final long generation;
    private final RegionizedWorldData data;
    private final MemberRef[] members;
    private final ContainerRef[] containers;
    private final long[] watched;
    private final Long2LongOpenHashMap epochs = new Long2LongOpenHashMap();
    private final int hopperAmount;
    private final int hopperTransfer;
    private final boolean cooldownWhenFull;
    private final boolean disableMoveEvent;
    private final AtomicReference<ClusterPlan> pending = new AtomicReference<>();

    private ClusterPlan active;
    private int nextOffset;
    private long lastHandledTick = Long.MIN_VALUE;
    private long inlineTick = Long.MIN_VALUE;
    private volatile boolean inFlight;
    private volatile boolean dead;

    ClusterState(
        final RegionClusters owner,
        final long generation,
        final RegionizedWorldData data,
        final MemberRef[] members,
        final ContainerRef[] containers,
        final long[] watched,
        final int hopperAmount,
        final int hopperTransfer,
        final boolean cooldownWhenFull,
        final boolean disableMoveEvent
    ) {
        this.owner = owner;
        this.generation = generation;
        this.data = data;
        this.members = members;
        this.containers = containers;
        this.watched = watched;
        this.hopperAmount = hopperAmount;
        this.hopperTransfer = hopperTransfer;
        this.cooldownWhenFull = cooldownWhenFull;
        this.disableMoveEvent = disableMoveEvent;
        for (final long position : watched) {
            this.epochs.put(position, data.tuff$blockEntityEpoch(position));
        }
    }

    long generation() {
        return this.generation;
    }

    MemberRef[] members() {
        return this.members;
    }

    ContainerRef[] containers() {
        return this.containers;
    }

    long[] watchedPositions() {
        return this.watched;
    }

    void kill() {
        this.dead = true;
        this.active = null;
        this.pending.set(null);
        this.inFlight = false;
    }

    /**
     * Releases a plan that is still in flight when the window closes. A worker that never answers
     * must not freeze the cluster forever; the late result, if it ever arrives, goes through the same
     * generation and fingerprint checks as any other plan.
     */
    void closeWindow() {
        if (this.active == null && this.pending.get() == null && this.inFlight) {
            this.inFlight = false;
            this.owner.markDirty();
        }
    }

    /**
     * Runs one member tick. The first member of the tick drives the whole cluster; the rest see
     * {@code lastHandledTick} and skip or inline with it.
     *
     * @param level level of the hopper
     * @return {@code true} when the caller must skip the vanilla body
     */
    boolean tick(final Level level) {
        final long now = level.getRedstoneGameTime();
        if (this.lastHandledTick == now) {
            return this.inlineTick != now;
        }
        if (this.active == null && !this.inFlight && this.owner.reliefEpoch() == 0L && this.pending.get() == null) {
            // calm region, nothing was ever shed: the cluster has no work to do and pays nothing
            this.lastHandledTick = now;
            return false;
        }
        final long started = System.nanoTime();
        final ClusterRefusal refusal = this.valid(level);
        ClusterMetrics.fingerprint(System.nanoTime() - started);
        if (refusal != null) {
            ClusterMetrics.refused(refusal);
            this.drop();
            this.lastHandledTick = now;
            this.inlineTick = now;
            return false;
        }
        ClusterPlan ready = this.pending.getAndSet(null);
        if (ready != null) {
            this.inFlight = false;
            if (ready.generation() == this.generation && this.active == null) {
                this.active = ready;
                this.nextOffset = 0;
            }
        }
        if (this.active != null && this.nextOffset >= this.active.horizon()) {
            this.active = null;
            if (this.owner.reliefEpoch() != 0L) {
                this.plan(level, now, false);
                ready = this.pending.getAndSet(null);
                if (ready != null && ready.generation() == this.generation) {
                    this.active = ready;
                    this.nextOffset = 0;
                    this.inFlight = false;
                }
            }
        }
        if (this.active != null) {
            return this.apply(level, now);
        }
        if (this.inFlight) {
            this.lastHandledTick = now;
            return true;
        }
        if (this.owner.reliefEpoch() != 0L) {
            if (!this.plan(level, now, true)) {
                this.lastHandledTick = now;
                return false;
            }
            ready = this.pending.getAndSet(null);
            if (ready != null && ready.generation() == this.generation) {
                this.active = ready;
                this.nextOffset = 0;
                this.inFlight = false;
                return this.apply(level, now);
            }
            this.lastHandledTick = now;
            return true;
        }
        this.lastHandledTick = now;
        return false;
    }

    /**
     * Captures the cluster and submits one horizon.
     *
     * @param level      level of the cluster
     * @param now        current region tick
     * @param beforeTick true when the snapshot is taken before this tick's hopper work
     * @return true when a plan was submitted
     */
    boolean plan(final Level level, final long now, final boolean beforeTick) {
        if (this.dead || this.active != null || this.inFlight || this.pending.get() != null) {
            return false;
        }
        final long firstTick = beforeTick ? now : now + 1L;
        final ClusterSnapshot snapshot = this.snapshot(level, firstTick, now);
        if (snapshot == null) {
            return false;
        }
        this.inFlight = true;
        ClusterMetrics.simulated();
        BlockEntityClusters.submit(new ClusterPlanTask(snapshot, BlockEntityClusters.horizon()), plan -> {
            this.inFlight = false;
            if (plan != null && !this.dead && plan.generation() == this.generation) {
                this.pending.set(plan);
            }
        });
        return true;
    }

    private boolean apply(final Level level, final long now) {
        final Live live = new Live(level, this);
        final ClusterRefusal refusal = live.resolve();
        if (refusal != null) {
            ClusterMetrics.refused(refusal);
            this.drop();
            this.lastHandledTick = now;
            this.inlineTick = now;
            return false;
        }
        final List<ClusterMutation> log = this.active.offsets().get(this.nextOffset);
        int applied = 0;
        for (final ClusterMutation mutation : log) {
            if (!live.apply(mutation)) {
                ClusterMetrics.refused(ClusterRefusal.APPLY_MISMATCH);
                this.drop();
                this.lastHandledTick = now;
                this.inlineTick = now;
                // the prefix that did land is a valid earlier vanilla state, so skipping the rest of
                // this tick is safer than replaying the tick from a half moved world
                return true;
            }
            applied++;
        }
        this.nextOffset++;
        live.commitEpochs(this);
        ClusterMetrics.applied(applied, this.members.length);
        this.lastHandledTick = now;
        if (this.nextOffset >= this.active.horizon()) {
            this.active = null;
            if (this.owner.reliefEpoch() != 0L) {
                this.plan(level, now, false);
            }
        }
        return true;
    }

    private void drop() {
        this.active = null;
        this.pending.set(null);
        this.inFlight = false;
        this.nextOffset = 0;
        this.owner.markDirty();
    }

    private @Nullable ClusterSnapshot snapshot(final Level level, final long firstTick, final long capturedTick) {
        if (level.getCurrentWorldData() != this.data) {
            ClusterMetrics.refused(ClusterRefusal.REGION);
            return null;
        }
        final Live live = new Live(level, this);
        final ClusterRefusal refusal = live.resolve();
        if (refusal != null) {
            ClusterMetrics.refused(refusal);
            return null;
        }
        final ClusterSnapshot.Container[] containerStates = new ClusterSnapshot.Container[this.containers.length];
        for (final ContainerRef ref : this.containers) {
            final Container container = live.containers[ref.id()];
            final ItemStack[] slots = new ItemStack[ref.size()];
            for (int slot = 0; slot < ref.size(); slot++) {
                final ItemStack stack = container.getItem(slot);
                slots[slot] = stack.isEmpty() ? ItemStack.EMPTY : stack.copy();
            }
            containerStates[ref.id()] = new ClusterSnapshot.Container(
                ref.id(),
                ref.size(),
                ref.maxStack(),
                ref.halfBoundary(),
                ref.memberIndex(),
                slots
            );
        }
        final ClusterSnapshot.Member[] memberStates = new ClusterSnapshot.Member[this.members.length];
        for (int index = 0; index < this.members.length; index++) {
            final MemberRef ref = this.members[index];
            memberStates[index] = new ClusterSnapshot.Member(
                index,
                ref.container(),
                ref.source(),
                ref.destination(),
                ref.blockedAbove(),
                ref.facing(),
                ref.enabled(),
                ref.hopper().cooldownTime,
                ref.hopper().tuff$tickedGameTime(),
                ref.maxStack()
            );
        }
        this.epochs.clear();
        for (final long position : this.watched) {
            this.epochs.put(position, this.data.tuff$blockEntityEpoch(position));
        }
        return new ClusterSnapshot(
            this.generation,
            firstTick,
            capturedTick,
            this.hopperAmount,
            this.hopperTransfer,
            this.cooldownWhenFull,
            memberStates,
            containerStates
        );
    }

    private @Nullable ClusterRefusal valid(final Level level) {
        final RegionizedWorldData current = level.getCurrentWorldData();
        if (current != this.data || current == null || current.tuff$blockEntityClusters() != this.owner) {
            return ClusterRefusal.REGION;
        }
        if (level.isClientSide()) {
            return ClusterRefusal.REGION;
        }
        if (level.spigotConfig.hopperCheck > 1) {
            return ClusterRefusal.HOPPER_CHECK;
        }
        if (level.spigotConfig.hopperAmount != this.hopperAmount
            || level.spigotConfig.hopperTransfer != this.hopperTransfer) {
            return ClusterRefusal.MISMATCH;
        }
        final WorldConfiguration.Hopper paper = level.paperConfig().hopper;
        if (paper.cooldownWhenFull != this.cooldownWhenFull || paper.disableMoveEvent != this.disableMoveEvent) {
            return ClusterRefusal.MISMATCH;
        }
        if (!current.skipHopperEvents
            || HopperInventorySearchEvent.getHandlerList().getRegisteredListeners().length != 0
            || PrepareHopperTransferEvent.getHandlerList().getRegisteredListeners().length != 0
            || PaperInventoryMoveItemEvent.getHandlerList().getRegisteredListeners().length != 0
            || InventoryMoveItemEvent.getHandlerList().getRegisteredListeners().length != 0) {
            return ClusterRefusal.PLUGIN;
        }
        final List<TickingBlockEntity> tickers = current.getBlockEntityTickers();
        for (final MemberRef ref : this.members) {
            if (ref.tickerIndex() >= tickers.size()
                || tickers.get(ref.tickerIndex()).getTileEntity() != ref.hopper()) {
                return ClusterRefusal.UNLOAD;
            }
            if (level.getBlockEntity(ref.pos()) != ref.hopper() || ref.hopper().isRemoved()
                || !level.shouldTickBlocksAt(ref.pos())) {
                return ClusterRefusal.UNLOAD;
            }
            if (ref.hopper().tuff$parkState != HopperPark.TICKING) {
                return ClusterRefusal.MISMATCH;
            }
            final BlockState memberState = level.getBlockState(ref.pos());
            if (memberState.getValue(HopperBlock.ENABLED) != ref.enabled()
                || memberState.getValue(HopperBlock.FACING) != ref.facing()) {
                return ClusterRefusal.MISMATCH;
            }
            if (ref.hopper().getMaxStackSize() != ref.maxStack()) {
                return ClusterRefusal.MISMATCH;
            }
            if (ref.hopper().getLootTable() != null) {
                return ClusterRefusal.LOOT;
            }
            if (!BlockEntityClusters.ownership().owns(level, ref.pos())) {
                return ClusterRefusal.FOREIGN;
            }
        }
        for (final ContainerRef ref : this.containers) {
            if (!BlockEntityClusters.ownership().owns(level, ref.pos())
                || ref.second() != null && !BlockEntityClusters.ownership().owns(level, ref.second())) {
                return ClusterRefusal.FOREIGN;
            }
            if (observed(level, ref.pos()) || ref.second() != null && observed(level, ref.second())) {
                return ClusterRefusal.OBSERVED;
            }
        }
        for (final long position : this.watched) {
            if (current.tuff$blockEntityEpoch(position) != this.epochs.get(position)) {
                return ClusterRefusal.MISMATCH;
            }
        }
        return null;
    }

    private static boolean observed(final Level level, final BlockPos pos) {
        for (final Direction direction : Direction.Plane.HORIZONTAL) {
            final BlockPos neighbour = pos.relative(direction);
            final BlockState state = level.getBlockState(neighbour);
            if (state.is(Blocks.COMPARATOR) || state.is(Blocks.OBSERVER)) {
                return true;
            }
            // vanilla notifies a comparator behind a redstone conductor too, so the check follows it
            if (state.isRedstoneConductor(level, neighbour)) {
                final BlockState behind = level.getBlockState(neighbour.relative(direction));
                if (behind.is(Blocks.COMPARATOR) || behind.is(Blocks.OBSERVER)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The live containers and members of one apply, resolved once and checked against the captured
     * shape. A mutation is only applied after its precondition, and every item write carries the
     * stack it expects.
     */
    private static final class Live {

        private final Level level;
        private final MemberRef[] members;
        private final ContainerRef[] refs;
        private final Container[] containers;
        private final Container[] first;
        private final Container[] second;
        private final LongOpenHashSet touched = new LongOpenHashSet();

        private Live(final Level level, final ClusterState state) {
            this.level = level;
            this.members = state.members;
            this.refs = state.containers;
            this.containers = new Container[this.refs.length];
            this.first = new Container[this.refs.length];
            this.second = new Container[this.refs.length];
        }

        private @Nullable ClusterRefusal resolve() {
            for (final ContainerRef ref : this.refs) {
                final BlockState blockState = this.level.getBlockState(ref.pos());
                final Container container = HopperBlockEntity.getBlockContainer(this.level, ref.pos(), blockState);
                if (container == null) {
                    return BlockEntityClusters.ownership().owns(this.level, ref.pos())
                        ? ClusterRefusal.MISMATCH : ClusterRefusal.FOREIGN;
                }
                if (container.getContainerSize() != ref.size() || container.getMaxStackSize() != ref.maxStack()) {
                    return ClusterRefusal.MISMATCH;
                }
                if (ref.doubleChest()) {
                    if (!(container instanceof CompoundContainer compound)) {
                        return ClusterRefusal.MISMATCH;
                    }
                    final BlockEntity firstHalf = this.level.getBlockEntity(ref.first());
                    final BlockEntity secondHalf = this.level.getBlockEntity(ref.second());
                    if (compound.container1 != firstHalf || compound.container2 != secondHalf) {
                        return ClusterRefusal.MISMATCH;
                    }
                    this.containers[ref.id()] = compound;
                    this.first[ref.id()] = compound.container1;
                    this.second[ref.id()] = compound.container2;
                } else {
                    if (container instanceof CompoundContainer) {
                        return ClusterRefusal.MISMATCH;
                    }
                    this.containers[ref.id()] = container;
                }
                if (container instanceof RandomizableContainer randomizable && randomizable.getLootTable() != null) {
                    return ClusterRefusal.LOOT;
                }
                if (ref.doubleChest()
                    && (lootTable(this.first[ref.id()]) || lootTable(this.second[ref.id()]))) {
                    return ClusterRefusal.LOOT;
                }
            }
            for (final MemberRef ref : this.members) {
                if (this.level.getBlockEntity(ref.pos()) != ref.hopper() || ref.hopper().isRemoved()) {
                    return ClusterRefusal.UNLOAD;
                }
                if (!this.level.shouldTickBlocksAt(ref.pos())) {
                    return ClusterRefusal.UNLOAD;
                }
                if (ref.hopper().tuff$parkState != HopperPark.TICKING) {
                    return ClusterRefusal.MISMATCH;
                }
                if (this.containers[ref.container()] != ref.hopper()) {
                    return ClusterRefusal.MISMATCH;
                }
            }
            return null;
        }

        private boolean apply(final ClusterMutation mutation) {
            if (mutation instanceof ClusterMutation.SlotWrite slot) {
                final Container container = this.containers[slot.container()];
                if (!ItemStack.matches(container.getItem(slot.slot()), slot.expected())) {
                    return false;
                }
                HopperBlockEntity.tuff$setSlotSilently(container, slot.slot(), slot.value());
                return true;
            }
            if (mutation instanceof ClusterMutation.CountWrite count) {
                final Container container = this.containers[count.container()];
                final ItemStack current = container.getItem(count.slot());
                if (!ItemStack.matches(current, count.expected())) {
                    return false;
                }
                current.setCount(count.count());
                return true;
            }
            if (mutation instanceof ClusterMutation.StateWrite state) {
                final HopperBlockEntity member = this.members[state.member()].hopper();
                if (member.cooldownTime != state.expectedCooldown()
                    || member.tuff$tickedGameTime() != state.expectedTickedGameTime()) {
                    return false;
                }
                member.tuff$timelineState(state.cooldown(), state.tickedGameTime());
                return true;
            }
            return this.applyChanged((ClusterMutation.Changed) mutation);
        }

        private boolean applyChanged(final ClusterMutation.Changed changed) {
            final ContainerRef ref = this.refs[changed.container()];
            final Container target;
            if (changed.half() < 0) {
                target = this.containers[ref.id()];
                this.touched.add(ref.pos().asLong());
                if (ref.doubleChest()) {
                    this.touched.add(ref.first().asLong());
                    this.touched.add(ref.second().asLong());
                }
            } else if (changed.half() == 0) {
                target = this.first[ref.id()];
                this.touched.add(ref.first().asLong());
            } else {
                target = this.second[ref.id()];
                this.touched.add(ref.second().asLong());
            }
            target.setChanged();
            return true;
        }

        private void commitEpochs(final ClusterState state) {
            for (final long position : this.touched) {
                state.epochs.put(position, state.data.tuff$blockEntityEpoch(position));
            }
        }

        private static boolean lootTable(final Container container) {
            return container instanceof RandomizableContainer randomizable && randomizable.getLootTable() != null;
        }
    }
}
