package kz.bejiihiu.tuff.async.loot;

import java.util.BitSet;
import java.util.List;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;

/**
 * One finished roll, ready for the region to apply.
 *
 * <p>Everything here is immutable by contract: the region copies nothing out of it, it writes the
 * planned stacks into the slots and drops the object. The array and the bit set are owned by this
 * value and never touched again once the worker returns.
 *
 * @param table       table the worker rolled, compared by identity to detect a reload
 * @param key         key the table was resolved from
 * @param seed        seed the roll used
 * @param generation  submission number, compared to the container state to detect a late roll
 * @param params      parameters the roll ran with, kept so a replay draws the same way
 * @param emptySlots  slots that were empty when the snapshot was taken
 * @param plan        contents of the scratch container after the placement, one entry per slot
 * @param roll        items the pools produced, in the order vanilla hands them to the event
 * @param workerNanos time the worker spent rolling
 */
record LootRoll(
    LootTable table,
    ResourceKey<LootTable> key,
    long seed,
    long generation,
    LootParams params,
    BitSet emptySlots,
    ItemStack[] plan,
    List<ItemStack> roll,
    long workerNanos
) {
}
