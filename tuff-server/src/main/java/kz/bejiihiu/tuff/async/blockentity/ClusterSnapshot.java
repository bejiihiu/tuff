package kz.bejiihiu.tuff.async.blockentity;

import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;

/**
 * An immutable copy of one cluster, taken on the region before a timeline is computed.
 *
 * <p>It carries only what the hopper model reads: the five slots of each hopper, the slots of each
 * block-container, the cooldown and tick time of each member, the direction and the enabled bit. No
 * live container, block entity or level crosses to the worker.
 *
 * @param generation       cluster generation the snapshot belongs to
 * @param firstTick        region tick of the first simulated tick
 * @param capturedTick     region tick the snapshot was read at
 * @param hopperAmount     hopper amount from the spigot config at capture
 * @param hopperTransfer   hopper transfer interval from the spigot config at capture
 * @param cooldownWhenFull whether Paper gives a hopper a full cooldown when the destination is full
 * @param members          hoppers in ticker order
 * @param containers       every container the cluster reads or writes
 */
record ClusterSnapshot(
    long generation,
    long firstTick,
    long capturedTick,
    int hopperAmount,
    int hopperTransfer,
    boolean cooldownWhenFull,
    Member[] members,
    Container[] containers
) {

    /**
     * One hopper of the cluster.
     *
     * @param index          member index in ticker order
     * @param container      own container id
     * @param source         container above, or minus one when the block above blocks instead
     * @param destination    container in front, never minus one for an eligible member
     * @param blockedAbove   true when there is no source container and the block above blocks
     * @param facing         hopper facing
     * @param enabled        redstone enabled bit
     * @param cooldown       cooldown at capture
     * @param tickedGameTime tick time at capture
     * @param maxStack       CraftBukkit max stack of the hopper
     */
    record Member(
        int index,
        int container,
        int source,
        int destination,
        boolean blockedAbove,
        Direction facing,
        boolean enabled,
        int cooldown,
        long tickedGameTime,
        int maxStack
    ) {
    }

    /**
     * One container of the cluster.
     *
     * @param id           container id inside the cluster
     * @param size         slot count
     * @param maxStack     container max stack
     * @param halfBoundary first half size for a double chest, minus one otherwise
     * @param memberIndex  member that owns this container, or minus one for a plain container
     * @param slots        copied slots, owned by the task after submission
     */
    record Container(int id, int size, int maxStack, int halfBoundary, int memberIndex, ItemStack[] slots) {
    }
}
