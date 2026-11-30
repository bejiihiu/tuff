package kz.bejiihiu.tuff.async.blockentity;

import net.minecraft.core.BlockPos;

/**
 * A container the cluster reads or writes, canonicalised so a double chest is one entry.
 *
 * @param id           container id inside the cluster
 * @param pos          canonical position, the smaller half for a double chest
 * @param first        compound first half, or the position itself for a single container
 * @param second       compound second half, or null
 * @param doubleChest  whether the container is a compound of two chest halves
 * @param size         slot count
 * @param maxStack     container max stack
 * @param halfBoundary first half size for a double chest, minus one otherwise
 * @param memberIndex  member that owns this container, or minus one
 */
record ContainerRef(
    int id,
    BlockPos pos,
    BlockPos first,
    BlockPos second,
    boolean doubleChest,
    int size,
    int maxStack,
    int halfBoundary,
    int memberIndex
) {
}
