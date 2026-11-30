package kz.bejiihiu.tuff.async.blockentity;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.HopperBlockEntity;

/**
 * The pure half of the hopper cluster: vanilla's transfer arithmetic over a {@link ClusterSnapshot}.
 *
 * <p>It is a transcription of {@code HopperBlockEntity.pushItemsTick}/{@code tryMoveItems}/
 * {@code ejectItems}/{@code hopperPush}/{@code suckInItems}/{@code hopperPull}/{@code addItem}/
 * {@code tryMoveInItem} with the world replaced by arrays. Every operation that changes an item is
 * appended to the current tick's log in vanilla's own order, and it carries the stack it expects,
 * so the region can refuse to write over something the model did not plan for.
 *
 * <p>The container set is deliberately narrow. A cluster only contains chests, barrels and hoppers,
 * because those are the containers whose slot rules are flat and whose {@code setChanged} is the only
 * observable side effect a transfer has. A furnace, a brewing stand, a composter and an entity
 * container all tick or filter on their own, so they keep the vanilla path.
 */
final class ClusterModel {

    private final SnapshotContainer[] containers;
    private final MemberState[] members;
    private final int amount;
    private final int transfer;
    private final boolean cooldownWhenFull;

    private List<ClusterMutation> current;
    private long now;

    private ClusterModel(final ClusterSnapshot snapshot) {
        this.amount = snapshot.hopperAmount();
        this.transfer = snapshot.hopperTransfer();
        this.cooldownWhenFull = snapshot.cooldownWhenFull();
        this.containers = new SnapshotContainer[snapshot.containers().length];
        for (final ClusterSnapshot.Container container : snapshot.containers()) {
            this.containers[container.id()] = new SnapshotContainer(container);
        }
        this.members = new MemberState[snapshot.members().length];
        for (final ClusterSnapshot.Member member : snapshot.members()) {
            this.members[member.index()] = new MemberState(member);
        }
    }

    /**
     * Runs the model for a horizon.
     *
     * @param snapshot cluster snapshot
     * @param horizon  ticks to simulate
     * @return one ordered log per tick
     */
    static ClusterPlan plan(final ClusterSnapshot snapshot, final int horizon) {
        final ClusterModel model = new ClusterModel(snapshot);
        final List<List<ClusterMutation>> offsets = new ArrayList<>(horizon);
        for (int tick = 0; tick < horizon; tick++) {
            model.current = new ArrayList<>();
            model.now = snapshot.firstTick() + tick;
            for (int member = 0; member < model.members.length; member++) {
                model.tick(member);
            }
            offsets.add(List.copyOf(model.current));
        }
        return new ClusterPlan(snapshot.generation(), snapshot.firstTick(), offsets);
    }

    private void tick(final int memberIndex) {
        final MemberState member = this.members[memberIndex];
        final int oldCooldown = member.cooldown;
        final long oldTicked = member.tickedGameTime;
        member.tickedGameTime = this.now;
        if (oldCooldown > 1) {
            member.cooldown = oldCooldown - 1;
            this.state(memberIndex, member.cooldown, oldCooldown, oldTicked);
            return;
        }
        // vanilla decrements to at most zero and then resets it before it looks for work
        member.cooldown = 0;
        this.state(memberIndex, 0, oldCooldown, oldTicked);
        if (!member.enabled) {
            return;
        }
        this.tryMoveItems(member);
    }

    private void tryMoveItems(final MemberState member) {
        final int fullState = this.fullState(member.container);
        boolean changed = false;
        if (fullState != HopperBlockEntity.HOPPER_EMPTY) {
            changed = this.eject(member);
        }
        if (changed || fullState != HopperBlockEntity.HOPPER_IS_FULL) {
            changed |= this.suck(member);
        }
        if (changed) {
            this.setCooldown(member.index, this.transfer);
            this.changed(member.container, -1);
        }
    }

    private boolean eject(final MemberState member) {
        if (member.destination < 0) {
            return false;
        }
        final SnapshotContainer destination = this.containers[member.destination];
        if (this.isFullContainer(destination)) {
            return false;
        }
        return this.hopperPush(member, destination);
    }

    private boolean hopperPush(final MemberState member, final SnapshotContainer destination) {
        final SnapshotContainer source = this.containers[member.container];
        boolean foundItem = false;
        for (int slot = 0; slot < source.size; slot++) {
            final ItemStack item = source.slots[slot];
            if (item.isEmpty()) {
                continue;
            }
            foundItem = true;
            final int moved = Math.min(this.amount, item.getCount());
            final ItemStack remaining = this.addItem(member.index, destination, item.copyWithCount(moved));
            final int remainingCount = remaining.getCount();
            if (remainingCount != moved) {
                final int newCount = item.getCount() - moved + remainingCount;
                this.slot(source, slot, item, newCount <= 0 ? ItemStack.EMPTY : item.copyWithCount(newCount));
                this.changed(destination.id, -1);
                return true;
            }
        }
        if (foundItem && this.cooldownWhenFull) {
            this.setCooldown(member.index, this.transfer);
        }
        return false;
    }

    private boolean suck(final MemberState member) {
        if (member.source >= 0) {
            final SnapshotContainer source = this.containers[member.source];
            for (int slot = 0; slot < source.size; slot++) {
                final ItemStack item = source.slots[slot];
                if (!item.isEmpty() && this.hopperPull(member, source, item, slot)) {
                    return true;
                }
            }
            return false;
        }
        if (member.blockedAbove) {
            return false;
        }
        // a hopper that reads entities is not a cluster member; discovery refuses it before a snapshot
        throw new IllegalStateException("an entity pull reached the hopper cluster model");
    }

    private boolean hopperPull(
        final MemberState member,
        final SnapshotContainer source,
        final ItemStack item,
        final int slot
    ) {
        final int moved = Math.min(this.amount, item.getCount());
        final ItemStack remaining = this.addItem(-1, this.containers[member.container], item.copyWithCount(moved));
        final int remainingCount = remaining.getCount();
        if (remainingCount != moved) {
            final int newCount = item.getCount() - moved + remainingCount;
            this.slot(source, slot, item, newCount <= 0 ? ItemStack.EMPTY : item.copyWithCount(newCount));
            this.changed(source.id, halfOf(source, slot));
            return true;
        }
        // a failed pull still notifies the source, and with cooldownWhenFull it still sets the cooldown
        this.changed(source.id, halfOf(source, slot));
        if (this.cooldownWhenFull) {
            this.setCooldown(member.index, this.transfer);
        }
        return false;
    }

    private ItemStack addItem(final int fromMember, final SnapshotContainer container, final ItemStack stack) {
        ItemStack remaining = stack;
        for (int slot = 0; slot < container.size && !remaining.isEmpty(); slot++) {
            remaining = this.tryMoveInItem(fromMember, container, remaining, slot);
        }
        return remaining;
    }

    private ItemStack tryMoveInItem(
        final int fromMember,
        final SnapshotContainer container,
        final ItemStack stack,
        final int slot
    ) {
        final ItemStack current = container.slots[slot];
        boolean success = false;
        final boolean wasEmpty = container.isEmpty();
        ItemStack remaining = stack;
        if (current.isEmpty()) {
            ItemStack leftover = ItemStack.EMPTY;
            if (!remaining.isEmpty() && remaining.getCount() > container.maxStack) {
                leftover = remaining.copyWithCount(remaining.getCount() - container.maxStack);
                remaining = remaining.copyWithCount(container.maxStack);
            }
            this.slot(container, slot, current, remaining);
            remaining = leftover;
            success = true;
        } else if (canMergeItems(current, remaining)) {
            final int space = Math.min(remaining.getMaxStackSize(), container.maxStack) - current.getCount();
            final int count = Math.min(remaining.getCount(), Math.max(space, 0));
            if (count > 0) {
                remaining = remaining.copyWithCount(remaining.getCount() - count);
                this.count(container, slot, current, current.getCount() + count);
                success = true;
            }
        }
        if (success) {
            if (wasEmpty && container.memberIndex >= 0) {
                final MemberState receiver = this.members[container.memberIndex];
                if (receiver.cooldown <= 8) {
                    final int skip = fromMember >= 0
                        && receiver.tickedGameTime >= this.members[fromMember].tickedGameTime ? 1 : 0;
                    this.setCooldown(receiver.index, this.transfer - skip);
                }
            }
            this.changed(container.id, -1);
        }
        return remaining;
    }

    private int fullState(final int containerId) {
        final SnapshotContainer container = this.containers[containerId];
        boolean empty = true;
        boolean full = true;
        for (int slot = 0; slot < container.size; slot++) {
            final ItemStack stack = container.slots[slot];
            if (stack.isEmpty()) {
                full = false;
                continue;
            }
            if (!full) {
                return HopperBlockEntity.HOPPER_HAS_ITEMS;
            }
            empty = false;
            if (stack.getCount() != stack.getMaxStackSize()) {
                return HopperBlockEntity.HOPPER_HAS_ITEMS;
            }
        }
        return empty ? HopperBlockEntity.HOPPER_EMPTY : full ? HopperBlockEntity.HOPPER_IS_FULL : HopperBlockEntity.HOPPER_HAS_ITEMS;
    }

    private boolean isFullContainer(final SnapshotContainer container) {
        for (int slot = 0; slot < container.size; slot++) {
            final ItemStack stack = container.slots[slot];
            if (stack.getCount() < stack.getMaxStackSize()) {
                return false;
            }
        }
        return true;
    }

    private static boolean canMergeItems(final ItemStack current, final ItemStack added) {
        return current.getCount() < current.getMaxStackSize() && ItemStack.isSameItemSameComponents(current, added);
    }

    private static int halfOf(final SnapshotContainer container, final int slot) {
        if (container.halfBoundary < 0) {
            return -1;
        }
        return slot >= container.halfBoundary ? 1 : 0;
    }

    private void slot(final SnapshotContainer container, final int slot, final ItemStack expected, final ItemStack value) {
        this.current.add(new ClusterMutation.SlotWrite(container.id, slot, copy(expected), value));
        container.slots[slot] = value;
    }

    private void count(final SnapshotContainer container, final int slot, final ItemStack expected, final int count) {
        this.current.add(new ClusterMutation.CountWrite(container.id, slot, copy(expected), count));
        container.slots[slot] = expected.copyWithCount(count);
    }

    private void setCooldown(final int memberIndex, final int cooldown) {
        final MemberState member = this.members[memberIndex];
        final int oldCooldown = member.cooldown;
        final long oldTicked = member.tickedGameTime;
        member.cooldown = cooldown;
        this.state(memberIndex, cooldown, oldCooldown, oldTicked);
    }

    private void state(final int memberIndex, final int cooldown, final int oldCooldown, final long oldTicked) {
        final MemberState member = this.members[memberIndex];
        this.current.add(new ClusterMutation.StateWrite(
            memberIndex,
            cooldown,
            member.tickedGameTime,
            oldCooldown,
            oldTicked
        ));
    }

    private void changed(final int container, final int half) {
        this.current.add(new ClusterMutation.Changed(container, half));
    }

    private static ItemStack copy(final ItemStack stack) {
        return stack.isEmpty() ? ItemStack.EMPTY : stack.copy();
    }

    /**
     * The model's own copy of a container, mutated as the simulation runs.
     */
    private static final class SnapshotContainer {

        private final int id;
        private final int size;
        private final int maxStack;
        private final int halfBoundary;
        private final int memberIndex;
        private final ItemStack[] slots;

        private SnapshotContainer(final ClusterSnapshot.Container container) {
            this.id = container.id();
            this.size = container.size();
            this.maxStack = container.maxStack();
            this.halfBoundary = container.halfBoundary();
            this.memberIndex = container.memberIndex();
            this.slots = container.slots();
        }

        private boolean isEmpty() {
            for (int slot = 0; slot < this.size; slot++) {
                if (!this.slots[slot].isEmpty()) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * The model's own copy of a hopper, mutated as the simulation runs.
     */
    private static final class MemberState {

        private final int index;
        private final int container;
        private final int source;
        private final int destination;
        private final boolean blockedAbove;
        private final boolean enabled;
        private final Direction facing;
        private int cooldown;
        private long tickedGameTime;

        private MemberState(final ClusterSnapshot.Member member) {
            this.index = member.index();
            this.container = member.container();
            this.source = member.source();
            this.destination = member.destination();
            this.blockedAbove = member.blockedAbove();
            this.enabled = member.enabled();
            this.facing = member.facing();
            this.cooldown = member.cooldown();
            this.tickedGameTime = member.tickedGameTime();
        }
    }
}
