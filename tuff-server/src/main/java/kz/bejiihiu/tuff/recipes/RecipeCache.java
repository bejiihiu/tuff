package kz.bejiihiu.tuff.recipes;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.BrewingInput;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeInput;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;

/**
 * One bounded, thread-safe cache of recipe lookups for a single recipe manager and recipe type.
 *
 * <p>The key is a hash of the inputs' item and components; the stored input is compared with the live
 * one before an entry is used, so a hash collision costs a scan and never a wrong recipe. Counts are
 * deliberately not part of the key or of the comparison: a furnace stack loses one item per cook and
 * still asks about the same recipe.
 *
 * <p>The cache is synchronous because region threads share it: two regions ticking furnaces of the
 * same type ask the same object. Only the map operation happens under the monitor; the recipe scan
 * itself runs outside it, so a cold key does not queue other regions behind a full recipe walk.
 *
 * <p>Entries are ordered by access. At capacity the least recently used entry goes, which is what
 * keeps a server with thousands of item variants from growing the cache without bound.
 *
 * @param <I> input shape of the recipe type
 * @param <T> recipe type
 */
final class RecipeCache<I extends RecipeInput, T extends Recipe<I>> {

    private final RecipeType<T> type;
    private final int capacity;
    private final RecipeCacheTally tally;
    private final Map<Integer, Slot<T>> slots;

    /**
     * Bumped by every invalidation. A scan that started before the bump must not install its answer
     * afterwards: the recipe set it read is the one that just went away.
     */
    private long epoch;

    /**
     * Creates an empty cache.
     *
     * @param type     recipe type every answer belongs to
     * @param capacity maximum number of inputs the cache keeps
     * @param tally    counters shared with every other cache of this server
     */
    RecipeCache(final RecipeType<T> type, final int capacity, final RecipeCacheTally tally) {
        this.type = type;
        this.capacity = capacity;
        this.tally = tally;
        this.slots = new LinkedHashMap<>(capacity, 0.75f, true);
    }

    /**
     * Answers one lookup, from the cache when the same input was seen before.
     *
     * @param input   recipe input to look up
     * @param manager recipe manager to ask on a miss
     * @param level   level handed to the recipes' own {@code matches}; the cooking and brewing recipes
     *                never read it, which is what lets the tests pass {@code null}
     * @return the matching recipe, or empty when the current recipe set has none
     */
    Optional<RecipeHolder<T>> get(final I input, final RecipeManager manager, final @Nullable Level level) {
        if (!cacheable(input)) {
            // an input shape whose item list does not describe it (a crafting grid carries a width and
            // a height) must not be cached: two different grids of the same items would collide
            return manager.getRecipeFor(this.type, input, level);
        }
        final int key = fingerprint(input);
        final long scannedIn;
        synchronized (this) {
            final Slot<T> slot = this.slots.get(key);
            if (slot != null && matches(slot.items(), input)) {
                this.tally.hit();
                return slot.result();
            }
            scannedIn = this.epoch;
        }
        // the scan is the expensive half; run it unlocked so a cold key cannot stall other regions
        final Optional<RecipeHolder<T>> result = manager.getRecipeFor(this.type, input, level);
        final ItemStack[] items = copy(input);
        synchronized (this) {
            // two threads may have missed the same cold key; both scanned and both count as a miss,
            // the later one simply replaces the earlier answer with the same recipe
            this.tally.miss();
            if (this.epoch != scannedIn) {
                // the recipe set changed while this scan ran; the answer is handed back once, as a
                // direct lookup would have, but it is not kept: it belongs to the set that went away
                return result;
            }
            this.slots.put(key, new Slot<>(items, result));
            this.trim();
        }
        return result;
    }

    /**
     * Drops every entry, which is what a changed recipe set requires.
     *
     * @return number of entries that were dropped
     */
    synchronized int invalidate() {
        final int dropped = this.slots.size();
        if (dropped > 0) {
            this.slots.clear();
        }
        this.epoch++;
        return dropped;
    }

    /**
     * Counts the entries currently held.
     *
     * @return number of cached inputs
     */
    synchronized int size() {
        return this.slots.size();
    }

    private void trim() {
        while (this.slots.size() > this.capacity) {
            final Iterator<Integer> eldest = this.slots.keySet().iterator();
            eldest.next();
            eldest.remove();
            this.tally.evicted();
        }
    }

    /**
     * Decides whether an input can be cached at all.
     *
     * <p>The cache describes an input by its slots and their items, so an input type that carries more
     * than that cannot be keyed by it. A {@code CraftingInput} carries a width and a height, and the
     * same six planks in a two by three and in a three by two grid are different questions with
     * different answers. Only the two shapes the block entities use are cached; anything else is
     * answered straight from the recipe manager, which is exactly what happened before the cache.
     *
     * @param input input of one lookup
     * @return whether this input may be cached
     */
    private static boolean cacheable(final RecipeInput input) {
        return input instanceof SingleRecipeInput || input instanceof BrewingInput;
    }

    /**
     * Hashes the inputs of one lookup.
     *
     * <p>Slot order and slot count matter, so a two item input never collides with a one item input by
     * construction. {@code ItemStack.hashItemAndComponents} is the vanilla hash of item plus
     * components, the same helper an item stack uses for itself. An empty slot hashes to zero instead
     * of asking the stack for its item, which an empty stack does not have.
     *
     * @param input input to hash
     * @return a hash of the input's items and components
     */
    static int fingerprint(final RecipeInput input) {
        int hash = input.size();
        for (int index = 0; index < input.size(); index++) {
            final ItemStack stack = input.getItem(index);
            hash = hash * 31 + (stack.isEmpty() ? 0 : ItemStack.hashItemAndComponents(stack));
        }
        return hash;
    }

    private static ItemStack[] copy(final RecipeInput input) {
        final ItemStack[] items = new ItemStack[input.size()];
        for (int index = 0; index < items.length; index++) {
            items[index] = input.getItem(index).copy();
        }
        return items;
    }

    /**
     * Compares a stored input with a live one.
     *
     * <p>This is the collision check: a hash hit is only used when the items and their components are
     * the same, so a stale or colliding entry turns into a scan instead of a wrong answer.
     *
     * @param stored input as it was when the entry was written
     * @param input  input of the current lookup
     * @return whether the entry may answer for this lookup
     */
    private static boolean matches(final ItemStack[] stored, final RecipeInput input) {
        if (stored.length != input.size()) {
            return false;
        }
        for (int index = 0; index < stored.length; index++) {
            final ItemStack cached = stored[index];
            final ItemStack live = input.getItem(index);
            if (cached.isEmpty() != live.isEmpty()) {
                return false;
            }
            if (!cached.isEmpty() && !ItemStack.isSameItemSameComponents(cached, live)) {
                return false;
            }
        }
        return true;
    }

    /**
     * One cached answer plus the input it belongs to.
     *
     * @param items  input items as they were copied at insertion time
     * @param result cached answer, empty when the recipe set had none for that input
     * @param <T>    recipe type
     */
    private record Slot<T extends Recipe<?>>(ItemStack[] items, Optional<RecipeHolder<T>> result) {
    }
}
