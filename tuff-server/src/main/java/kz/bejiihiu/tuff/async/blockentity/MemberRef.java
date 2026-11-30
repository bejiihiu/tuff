package kz.bejiihiu.tuff.async.blockentity;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.entity.HopperBlockEntity;

/**
 * The fixed part of a member: where it is, which container is its own, and what it reads and writes.
 *
 * <p>The mutable part (cooldown, tick time, slots) is captured per snapshot; this record is what
 * discovery decided and what the fingerprint revalidates.
 *
 * @param pos           hopper position
 * @param tickerIndex   index in the region's block entity ticker list at discovery
 * @param hopper        live hopper, for identity checks
 * @param container     own container id
 * @param source        container above, or minus one
 * @param destination   container in front
 * @param blockedAbove  whether the block above blocks the pull instead of a container
 * @param facing        hopper facing
 * @param enabled       redstone enabled bit
 * @param maxStack      CraftBukkit max stack
 */
record MemberRef(
    BlockPos pos,
    int tickerIndex,
    HopperBlockEntity hopper,
    int container,
    int source,
    int destination,
    boolean blockedAbove,
    Direction facing,
    boolean enabled,
    int maxStack
) {
}
