package kz.bejiihiu.tuff.async.loot;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import kz.bejiihiu.tuff.compute.ComputeTask;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.RandomSource;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;

/**
 * The body that runs on a compute worker: roll one loot table from its seed and place the result in a
 * scratch container.
 *
 * <p>Everything it needs is in the constructor and immutable. It reads no world state that the region
 * did not hand it, writes nothing shared and returns one value, which is the whole contract a compute
 * task has to honour. The scratch container is a {@link SimpleContainer}: an array with no level, no
 * block entity and no players behind it, seeded with the contents the real container held so that
 * vanilla's own slot selection lands on the same slots.
 *
 * <p>Vanilla's {@code LootTable.fill} cannot be called here, because it fires the
 * {@code LootGenerateEvent} and a plugin must never run on a worker. The roll and the placement are
 * the two halves around that event, and both are the vanilla code: {@code getRandomItems} and
 * {@code placeRolledItems}, the method {@code fill} itself now delegates to.
 */
final class LootRollTask implements ComputeTask<LootRoll> {

    private final LootTable table;
    private final ResourceKey<LootTable> key;
    private final long seed;
    private final long generation;
    private final LootParams params;
    private final ItemStack[] contents;
    private final BitSet emptySlots;

    /**
     * Creates the body of one roll.
     *
     * @param table       table to roll
     * @param key         key the table was resolved from
     * @param seed        seed of the roll
     * @param generation  submission number the result carries back
     * @param params      loot parameters, origin and luck only
     * @param contents    contents of the container when the snapshot was taken, one entry per slot
     * @param emptySlots  slots that were empty in that snapshot
     */
    LootRollTask(
        final LootTable table,
        final ResourceKey<LootTable> key,
        final long seed,
        final long generation,
        final LootParams params,
        final ItemStack[] contents,
        final BitSet emptySlots
    ) {
        this.table = table;
        this.key = key;
        this.seed = seed;
        this.generation = generation;
        this.params = params;
        this.contents = contents;
        this.emptySlots = emptySlots;
    }

    /**
     * Returns a copy of this body that carries the generation of its submission.
     *
     * @param submission generation handed out by the container state
     * @return the body to submit
     */
    LootRollTask withGeneration(final long submission) {
        return new LootRollTask(this.table, this.key, this.seed, submission, this.params, this.contents, this.emptySlots);
    }

    @Override
    public LootRoll execute() {
        final long started = System.nanoTime();
        final RandomSource random = RandomSource.create(this.seed);
        final SimpleContainer buffer = new SimpleContainer(this.contents.length);
        for (int slot = 0; slot < this.contents.length; slot++) {
            final ItemStack stack = this.contents[slot];
            if (!stack.isEmpty()) {
                buffer.setItem(slot, stack);
            }
        }
        final ObjectArrayList<ItemStack> rolled = this.table.getRandomItems(this.params, random);
        // the event runs on the region and gets the loot as the pools produced it, before the
        // placement splits and shuffles the very same stacks
        final List<ItemStack> asRolled = copyOf(rolled);
        this.table.placeRolledItems(buffer, rolled, random);
        final ItemStack[] plan = new ItemStack[this.contents.length];
        for (int slot = 0; slot < plan.length; slot++) {
            plan[slot] = buffer.getItem(slot);
        }
        return new LootRoll(
            this.table,
            this.key,
            this.seed,
            this.generation,
            this.params,
            (BitSet) this.emptySlots.clone(),
            plan,
            asRolled,
            System.nanoTime() - started
        );
    }

    private static List<ItemStack> copyOf(final List<ItemStack> stacks) {
        final List<ItemStack> copy = new ArrayList<>(stacks.size());
        for (final ItemStack stack : stacks) {
            copy.add(stack.copy());
        }
        return List.copyOf(copy);
    }
}
