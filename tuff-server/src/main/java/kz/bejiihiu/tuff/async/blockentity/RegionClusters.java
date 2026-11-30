package kz.bejiihiu.tuff.async.blockentity;

import io.papermc.paper.event.inventory.PaperInventoryMoveItemEvent;
import io.papermc.paper.event.inventory.PrepareHopperTransferEvent;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.event.inventory.HopperInventorySearchEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.jspecify.annotations.Nullable;

/**
 * The clusters of one region: discovery, the candidate list, and the relief window hook.
 *
 * <p>Discovery runs only when a relief window opens, or after a cluster was dropped. It reads the
 * candidate positions the tick path collected, resolves every hopper's source and destination,
 * unions the hoppers that share a container, and rejects a component with any position outside the
 * region, any unsupported container, any comparator or observer, or any plugin listener. The result is
 * cached until something invalidates it.
 *
 * <p>The tick path itself stays cheap: it records a candidate position and looks up the member map.
 * A region with no relief window never builds a cluster and never pays for a fingerprint.
 */
final class RegionClusters {

    private static final int MAX_CANDIDATES = 4096;
    private static final int MAX_PLANS_PER_WINDOW = 4;

    private final RegionizedWorldData data;
    private final LongOpenHashSet candidates = new LongOpenHashSet();
    private final Map<Long, ClusterState> byMember = new HashMap<>();
    private List<ClusterState> clusters = List.of();
    private @Nullable Level level;
    private long generation;
    private long reliefEpoch;
    private int cursor;
    private boolean dirty = true;

    RegionClusters(final RegionizedWorldData data, final Level level) {
        this.data = data;
        this.level = level;
    }

    long reliefEpoch() {
        return this.reliefEpoch;
    }

    @Nullable ClusterState stateFor(final long position) {
        return this.byMember.get(position);
    }

    void candidate(final long position) {
        if (this.candidates.size() >= MAX_CANDIDATES && !this.candidates.contains(position)) {
            return;
        }
        if (this.candidates.add(position)) {
            this.dirty = true;
        }
    }

    void markDirty() {
        this.dirty = true;
    }

    void openWindow(final long epoch) {
        this.reliefEpoch = epoch;
        final @Nullable Level current = this.level;
        if (current == null) {
            return;
        }
        this.discover(current);
        final long now = current.getRedstoneGameTime();
        final int size = this.clusters.size();
        int planned = 0;
        for (int index = 0; index < size && planned < MAX_PLANS_PER_WINDOW; index++) {
            final ClusterState state = this.clusters.get((this.cursor + index) % size);
            if (state.plan(current, now, false)) {
                planned++;
            }
        }
        this.cursor = size == 0 ? 0 : (this.cursor + planned) % size;
        ClusterMetrics.reliefWindow(planned > 0);
    }

    void closeWindow(final long epoch) {
        if (this.reliefEpoch == epoch) {
            this.reliefEpoch = 0L;
            for (final ClusterState state : this.clusters) {
                state.closeWindow();
            }
        }
    }

    private void discover(final Level current) {
        this.level = current;
        if (!this.dirty) {
            return;
        }
        if (Blocked.byPlugins(current, this.data)) {
            // stay dirty: a window after the plugin is gone or the interval is one again retries
            return;
        }
        for (final ClusterState old : this.clusters) {
            old.kill();
        }
        this.byMember.clear();
        this.generation++;
        this.data.tuff$clearWatchedBlockEntities();

        final Map<Long, Candidate> eligible = new HashMap<>();
        for (final long key : this.candidates.toLongArray()) {
            final BlockPos pos = BlockPos.of(key);
            final BlockEntity blockEntity = current.getBlockEntity(pos);
            if (!(blockEntity instanceof HopperBlockEntity hopper) || hopper.isRemoved()) {
                this.candidates.remove(key);
                this.dirty = true;
                continue;
            }
            final @Nullable Candidate candidate = this.candidate(current, pos, hopper);
            if (candidate != null) {
                eligible.put(key, candidate);
            }
        }
        final List<TickingBlockEntity> tickers = this.data.getBlockEntityTickers();
        final Map<Long, Integer> tickerIndex = new HashMap<>();
        for (int index = 0; index < tickers.size(); index++) {
            tickerIndex.put(tickers.get(index).getPos().asLong(), index);
        }
        final Map<Long, List<Long>> shared = new HashMap<>();
        for (final Candidate candidate : eligible.values()) {
            for (final long containerKey : candidate.containerKeys()) {
                shared.computeIfAbsent(containerKey, ignored -> new ArrayList<>()).add(candidate.pos().asLong());
            }
        }
        final Map<Long, Long> parent = new HashMap<>();
        for (final long key : eligible.keySet()) {
            parent.put(key, key);
        }
        for (final List<Long> group : shared.values()) {
            for (int index = 1; index < group.size(); index++) {
                union(parent, group.getFirst(), group.get(index));
            }
        }
        final Map<Long, List<Long>> components = new LinkedHashMap<>();
        for (final long key : eligible.keySet()) {
            components.computeIfAbsent(find(parent, key), ignored -> new ArrayList<>()).add(key);
        }
        final List<ClusterState> built = new ArrayList<>();
        for (final List<Long> component : components.values()) {
            if (component.size() > BlockEntityClusters.MAX_CLUSTER_SIZE) {
                ClusterMetrics.refused(ClusterRefusal.BUDGET);
                continue;
            }
            final @Nullable ClusterState state = this.build(current, component, eligible, tickerIndex);
            if (state != null) {
                built.add(state);
            }
        }
        for (final ClusterState state : built) {
            for (final MemberRef member : state.members()) {
                this.byMember.put(member.pos().asLong(), state);
            }
            for (final long position : state.watchedPositions()) {
                this.data.tuff$watchBlockEntity(position);
            }
        }
        this.clusters = List.copyOf(built);
        this.dirty = false;
        ClusterMetrics.seen(built.size());
    }

    private @Nullable ClusterState build(
        final Level current,
        final List<Long> component,
        final Map<Long, Candidate> eligible,
        final Map<Long, Integer> tickerIndex
    ) {
        final List<Candidate> ordered = new ArrayList<>(component.size());
        for (final long key : component) {
            final @Nullable Integer index = tickerIndex.get(key);
            if (index == null) {
                ClusterMetrics.refused(ClusterRefusal.UNLOAD);
                return null;
            }
            ordered.add(eligible.get(key));
        }
        ordered.sort(Comparator.comparingInt(candidate -> tickerIndex.get(candidate.pos().asLong())));
        final Map<Long, Integer> memberByOwnKey = new HashMap<>();
        for (int index = 0; index < ordered.size(); index++) {
            memberByOwnKey.put(ordered.get(index).own().pos().asLong(), index);
        }
        final Map<Long, ContainerRef> unique = new HashMap<>();
        for (final Candidate candidate : ordered) {
            for (final ContainerRef ref : candidate.refs()) {
                unique.putIfAbsent(ref.pos().asLong(), ref);
            }
        }
        final List<Long> keys = new ArrayList<>(unique.keySet());
        keys.sort(Long::compare);
        if (keys.size() > BlockEntityClusters.MAX_CLUSTER_CONTAINERS) {
            ClusterMetrics.refused(ClusterRefusal.BUDGET);
            return null;
        }
        final ContainerRef[] containers = new ContainerRef[keys.size()];
        final Map<Long, Integer> idByKey = new HashMap<>();
        for (int index = 0; index < keys.size(); index++) {
            final long key = keys.get(index);
            idByKey.put(key, index);
            final ContainerRef template = unique.get(key);
            containers[index] = new ContainerRef(
                index,
                template.pos(),
                template.first(),
                template.second(),
                template.doubleChest(),
                template.size(),
                template.maxStack(),
                template.halfBoundary(),
                memberByOwnKey.getOrDefault(key, -1)
            );
        }
        final MemberRef[] members = new MemberRef[ordered.size()];
        for (int index = 0; index < ordered.size(); index++) {
            final Candidate candidate = ordered.get(index);
            members[index] = new MemberRef(
                candidate.pos(),
                tickerIndex.get(candidate.pos().asLong()),
                candidate.hopper(),
                idByKey.get(candidate.own().pos().asLong()),
                candidate.source() == null ? -1 : idByKey.get(candidate.source().pos().asLong()),
                idByKey.get(candidate.destination().pos().asLong()),
                candidate.blockedAbove(),
                candidate.facing(),
                candidate.enabled(),
                candidate.maxStack()
            );
        }
        final LongOpenHashSet watched = new LongOpenHashSet();
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (final MemberRef member : members) {
            watched.add(member.pos().asLong());
            watched.add(member.pos().above().asLong());
            if (!BlockEntityClusters.ownership().owns(current, member.pos())) {
                ClusterMetrics.refused(ClusterRefusal.FOREIGN);
                return null;
            }
            minX = Math.min(minX, member.pos().getX());
            minY = Math.min(minY, member.pos().getY());
            minZ = Math.min(minZ, member.pos().getZ());
            maxX = Math.max(maxX, member.pos().getX());
            maxY = Math.max(maxY, member.pos().getY());
            maxZ = Math.max(maxZ, member.pos().getZ());
        }
        for (final ContainerRef container : containers) {
            watched.add(container.pos().asLong());
            watched.add(container.first().asLong());
            if (container.second() != null) {
                watched.add(container.second().asLong());
            }
            if (!BlockEntityClusters.ownership().owns(current, container.pos())
                || container.second() != null && !BlockEntityClusters.ownership().owns(current, container.second())) {
                ClusterMetrics.refused(ClusterRefusal.FOREIGN);
                return null;
            }
            if (observed(current, container.pos()) || container.second() != null && observed(current, container.second())) {
                ClusterMetrics.refused(ClusterRefusal.OBSERVED);
                return null;
            }
            minX = Math.min(minX, container.pos().getX());
            minY = Math.min(minY, container.pos().getY());
            minZ = Math.min(minZ, container.pos().getZ());
            maxX = Math.max(maxX, container.pos().getX());
            maxY = Math.max(maxY, container.pos().getY());
            maxZ = Math.max(maxZ, container.pos().getZ());
        }
        final BlockPos center = new BlockPos((minX + maxX) / 2, (minY + maxY) / 2, (minZ + maxZ) / 2);
        final int radius = Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ)) / 2 + 1;
        if (!BlockEntityClusters.ownership().ownsCube(current, center, radius)) {
            ClusterMetrics.refused(ClusterRefusal.FOREIGN);
            return null;
        }
        final var paper = current.paperConfig().hopper;
        return new ClusterState(
            this,
            this.generation,
            this.data,
            members,
            containers,
            watched.toLongArray(),
            current.spigotConfig.hopperAmount,
            current.spigotConfig.hopperTransfer,
            paper.cooldownWhenFull,
            paper.disableMoveEvent
        );
    }

    private @Nullable Candidate candidate(final Level current, final BlockPos pos, final HopperBlockEntity hopper) {
        if (hopper.tuff$parkState != HopperPark.TICKING || hopper.getLootTable() != null) {
            return null;
        }
        if (!current.shouldTickBlocksAt(pos)) {
            return null;
        }
        if (!BlockEntityClusters.ownership().owns(current, pos)) {
            return null;
        }
        final BlockState memberState = current.getBlockState(pos);
        final Direction facing = memberState.getValue(HopperBlock.FACING);
        final boolean enabled = memberState.getValue(HopperBlock.ENABLED);
        final BlockPos above = pos.above();
        final BlockState aboveState = current.getBlockState(above);
        final @Nullable ContainerRef source;
        final boolean blocked;
        if (aboveState.hasBlockEntity()) {
            source = this.container(current, above, aboveState);
            if (source == null) {
                return null;
            }
            blocked = false;
        } else {
            source = null;
            blocked = aboveState.isCollisionShapeFullBlock(current, above)
                && !aboveState.is(BlockTags.DOES_NOT_BLOCK_HOPPERS);
            if (!blocked) {
                // an open hopper reads item entities every tick, which no snapshot can carry
                return null;
            }
        }
        final BlockPos destinationPos = pos.relative(facing);
        final BlockState destinationState = current.getBlockState(destinationPos);
        if (!destinationState.hasBlockEntity()) {
            return null;
        }
        final @Nullable ContainerRef destination = this.container(current, destinationPos, destinationState);
        if (destination == null) {
            return null;
        }
        if (!BlockEntityClusters.ownership().owns(current, above)) {
            return null;
        }
        final ContainerRef own = new ContainerRef(-1, pos, pos, null, false, 5, hopper.getMaxStackSize(), -1, -1);
        return new Candidate(pos, hopper, own, source, destination, blocked, facing, enabled, hopper.getMaxStackSize());
    }

    private @Nullable ContainerRef container(final Level current, final BlockPos pos, final BlockState state) {
        if (!BlockEntityClusters.ownership().owns(current, pos)) {
            return null;
        }
        final @Nullable Container container = HopperBlockEntity.getBlockContainer(current, pos, state);
        if (container == null) {
            return null;
        }
        if (container instanceof CompoundContainer compound) {
            if (!(compound.container1 instanceof ChestBlockEntity) || !(compound.container2 instanceof ChestBlockEntity)) {
                return null;
            }
            final BlockPos first = ((BlockEntity) compound.container1).getBlockPos();
            final BlockPos second = ((BlockEntity) compound.container2).getBlockPos();
            final BlockPos canonical = first.asLong() <= second.asLong() ? first : second;
            return new ContainerRef(
                -1,
                canonical,
                first,
                second,
                true,
                compound.getContainerSize(),
                compound.getMaxStackSize(),
                compound.container1.getContainerSize(),
                -1
            );
        }
        if (container instanceof ChestBlockEntity chest) {
            return new ContainerRef(-1, chest.getBlockPos(), chest.getBlockPos(), null, false, container.getContainerSize(), container.getMaxStackSize(), -1, -1);
        }
        if (container instanceof BarrelBlockEntity barrel) {
            return new ContainerRef(-1, barrel.getBlockPos(), barrel.getBlockPos(), null, false, container.getContainerSize(), container.getMaxStackSize(), -1, -1);
        }
        if (container instanceof HopperBlockEntity other) {
            return new ContainerRef(-1, other.getBlockPos(), other.getBlockPos(), null, false, 5, other.getMaxStackSize(), -1, -1);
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

    private static long find(final Map<Long, Long> parent, final long key) {
        long root = key;
        while (parent.get(root) != root) {
            root = parent.get(root);
        }
        long current = key;
        while (parent.get(current) != root) {
            final long next = parent.get(current);
            parent.put(current, root);
            current = next;
        }
        return root;
    }

    private static void union(final Map<Long, Long> parent, final long first, final long second) {
        final long firstRoot = find(parent, first);
        final long secondRoot = find(parent, second);
        if (firstRoot != secondRoot) {
            parent.put(secondRoot, firstRoot);
        }
    }

    /**
     * A hopper that passed the shape checks, with the containers it reads and writes.
     *
     * @param pos           position
     * @param hopper        live hopper
     * @param own           own container
     * @param source        source container, or null when the block above blocks
     * @param destination   destination container
     * @param blockedAbove  whether the block above blocks instead of a container
     * @param facing        facing
     * @param enabled       redstone bit
     * @param maxStack      CraftBukkit max stack
     */
    private record Candidate(
        BlockPos pos,
        HopperBlockEntity hopper,
        ContainerRef own,
        @Nullable ContainerRef source,
        ContainerRef destination,
        boolean blockedAbove,
        Direction facing,
        boolean enabled,
        int maxStack
    ) {

        private List<ContainerRef> refs() {
            final List<ContainerRef> refs = new ArrayList<>(3);
            refs.add(this.own);
            if (this.source != null) {
                refs.add(this.source);
            }
            refs.add(this.destination);
            return refs;
        }

        private List<Long> containerKeys() {
            final List<Long> keys = new ArrayList<>(3);
            keys.add(this.own.pos().asLong());
            if (this.source != null) {
                keys.add(this.source.pos().asLong());
            }
            keys.add(this.destination.pos().asLong());
            return keys;
        }
    }

    /**
     * The plugin and config rule a cluster cannot work around.
     */
    private static final class Blocked {

        private Blocked() {
        }

        private static boolean byPlugins(final Level level, final RegionizedWorldData data) {
            if (level.spigotConfig.hopperCheck > 1) {
                ClusterMetrics.refused(ClusterRefusal.HOPPER_CHECK);
                return true;
            }
            if (!data.skipHopperEvents
                || HopperInventorySearchEvent.getHandlerList().getRegisteredListeners().length != 0
                || PrepareHopperTransferEvent.getHandlerList().getRegisteredListeners().length != 0
                || PaperInventoryMoveItemEvent.getHandlerList().getRegisteredListeners().length != 0
                || InventoryMoveItemEvent.getHandlerList().getRegisteredListeners().length != 0) {
                ClusterMetrics.refused(ClusterRefusal.PLUGIN);
                return true;
            }
            return false;
        }
    }
}
