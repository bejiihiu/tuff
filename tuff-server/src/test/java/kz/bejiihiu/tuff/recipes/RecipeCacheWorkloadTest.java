package kz.bejiihiu.tuff.recipes;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeInput;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the cache is for: a farm of block entities that ask about more than one input.
 *
 * <p>The workload is a furnace farm whose input alternates between two ore types on every tick - what a
 * hopper line does when it interleaves two ores, and the case vanilla's one-slot memory cannot cover.
 * The stacks shrink as they cook, so the test also proves that a changing count does not turn a hit
 * into a miss.
 *
 * <p>Counters are read as deltas because every test in this class shares the process-wide tally.
 */
@AllFeatures
@Timeout(240)
class RecipeCacheWorkloadTest {

    /**
     * Furnaces in the simulated farm. Folia spreads them over regions, which is why the cache has to be
     * thread safe in the first place.
     */
    private static final int FURNACES = 32;

    /**
     * Ticks each furnace runs.
     */
    private static final int TICKS = 200;

    @Test
    void aFurnaceFarmHitsMostOfTheTime() {
        final RecipeManager manager = manager();
        final CachedRecipeCheck<SingleRecipeInput, SmeltingRecipe> check = new CachedRecipeCheck<>(RecipeType.SMELTING);
        final SingleSlotCheck vanilla = new SingleSlotCheck(manager);
        final List<Furnace> furnaces = furnaces();

        // warm the cache the way the first ticks of the farm would
        for (final Furnace furnace : furnaces) {
            furnace.warm();
            for (int tick = 0; tick < 2; tick++) {
                check.lookup(new SingleRecipeInput(furnace.tick()), manager, null);
            }
        }
        final RecipeCacheSnapshot before = RecipeCaches.snapshot();

        for (final Furnace furnace : furnaces) {
            for (int tick = 0; tick < TICKS; tick++) {
                final SingleRecipeInput input = new SingleRecipeInput(furnace.tick());
                final Optional<RecipeHolder<SmeltingRecipe>> cached = check.lookup(input, manager, null);
                final Optional<RecipeHolder<SmeltingRecipe>> reference = vanilla.getRecipeFor(input);
                assertEquals(reference.map(holder -> holder.id().identifier().toString()),
                    cached.map(holder -> holder.id().identifier().toString()),
                    () -> "a cached answer must equal the uncached one, furnace " + furnace);
            }
        }

        final RecipeCacheSnapshot after = RecipeCaches.snapshot();
        final long hits = after.hits() - before.hits();
        final long misses = after.misses() - before.misses();
        assertEquals((long) FURNACES * TICKS, hits + misses, "every lookup is counted exactly once");
        assertTrue(misses <= 4L, "two ore types cannot need more than a couple of scans, got " + misses);
        final double hitRate = (double) hits / (double) (hits + misses);
        System.out.println("[tuff-recipes] farm: " + FURNACES + " furnaces x " + TICKS + " ticks, "
            + hits + " hits / " + misses + " misses, hit rate " + String.format(Locale.ROOT, "%.2f%%", hitRate * 100.0d)
            + ", vanilla single-slot re-scans " + vanilla.rescans());
        assertTrue(hitRate > 0.6d, "a furnace farm must hit the cache, got " + hitRate);
        assertEquals((long) FURNACES * TICKS, vanilla.rescans(),
            "the single slot has to re-scan on every alternating tick, so the cache is the whole win");
    }

    @Test
    void capacityEvictsAndCountsTheEviction() {
        final RecipeManager manager = manager();
        final CachedRecipeCheck<SingleRecipeInput, SmeltingRecipe> check = new CachedRecipeCheck<>(RecipeType.SMELTING);
        final List<SingleRecipeInput> inputs = manyInputs(RecipeCaches.CAPACITY * 3);
        final RecipeCacheSnapshot before = RecipeCaches.snapshot();

        for (final SingleRecipeInput input : inputs) {
            check.lookup(input, manager, null);
        }

        final RecipeCacheSnapshot after = RecipeCaches.snapshot();
        final long evictions = after.evictions() - before.evictions();
        System.out.println("[tuff-recipes] capacity: " + inputs.size() + " distinct inputs, capacity "
            + RecipeCaches.CAPACITY + ", evictions " + evictions + ", live entries " + after.entries());
        assertTrue(evictions >= inputs.size() - RecipeCaches.CAPACITY,
            "every input over capacity must push one entry out, got " + evictions);
        assertEquals(RecipeCaches.CAPACITY, after.capacity(), "one cache holds a bounded number of inputs");

        final long missesBefore = RecipeCaches.snapshot().misses();
        check.lookup(inputs.getLast(), manager, null);
        assertEquals(missesBefore, RecipeCaches.snapshot().misses(), "the newest input is still cached");
    }

    @Test
    void regionsShareOneCacheWithoutLosingAnAnswer() {
        final RecipeManager manager = manager();
        final CachedRecipeCheck<SingleRecipeInput, SmeltingRecipe> check = new CachedRecipeCheck<>(RecipeType.SMELTING);
        final List<SingleRecipeInput> inputs = manyInputs(RecipeCaches.CAPACITY);
        final int threads = 8;
        final int lookupsPerThread = 200;
        final RecipeCacheSnapshot before = RecipeCaches.snapshot();
        final AtomicInteger mismatches = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch start = new CountDownLatch(1);

        final List<Thread> workers = new ArrayList<>(threads);
        for (int index = 0; index < threads; index++) {
            final int worker = index;
            workers.add(Thread.ofVirtual().name("recipe-cache-" + index).unstarted(() -> {
                try {
                    start.await();
                    for (int lookup = 0; lookup < lookupsPerThread; lookup++) {
                        final SingleRecipeInput input = inputs.get((worker + lookup) % inputs.size());
                        final Optional<RecipeHolder<SmeltingRecipe>> cached = check.lookup(input, manager, null);
                        final Optional<RecipeHolder<SmeltingRecipe>> reference = manager.getRecipeFor(RecipeType.SMELTING, input, null);
                        if (!cached.flatMap(holder -> Optional.of(holder.id())).equals(reference.flatMap(holder -> Optional.of(holder.id())))) {
                            mismatches.incrementAndGet();
                        }
                    }
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException | Error error) {
                    failure.compareAndSet(null, error);
                }
            }));
        }
        workers.forEach(Thread::start);
        start.countDown();
        for (final Thread worker : workers) {
            try {
                worker.join();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }

        assertNull(failure.get(), () -> "a shared cache must not throw: " + failure.get());
        assertEquals(0, mismatches.get(), "concurrent lookups must still answer like the recipe manager");
        final RecipeCacheSnapshot after = RecipeCaches.snapshot();
        final long hits = after.hits() - before.hits();
        final long misses = after.misses() - before.misses();
        System.out.println("[tuff-recipes] concurrent: " + threads + " x " + lookupsPerThread + " lookups, "
            + hits + " hits / " + misses + " misses, mismatches " + mismatches.get());
        assertEquals((long) threads * lookupsPerThread, hits + misses,
            "every concurrent lookup is counted exactly once");
    }

    @Test
    void theCounterSurfaceReportsTheNumbers() {
        final RecipeManager manager = manager();
        final CachedRecipeCheck<SingleRecipeInput, SmeltingRecipe> check = new CachedRecipeCheck<>(RecipeType.SMELTING);
        final SingleRecipeInput input = new SingleRecipeInput(new ItemStack(Items.RAW_COPPER, 8));
        check.lookup(input, manager, null);
        check.lookup(input, manager, null);

        final RecipeCacheSnapshot snapshot = RecipeCaches.snapshot();
        final String report = String.join("\n", snapshot.lines());
        assertTrue(snapshot.lookups() >= 2L, "the two lookups must be counted");
        assertTrue(report.contains("hits"), () -> "the report must print the counters: " + report);
        assertTrue(report.contains("evictions"), () -> "the report must print the evictions: " + report);
        assertTrue(report.contains("recipe cache"), () -> "the report must name the cache: " + report);
    }

    private static List<Furnace> furnaces() {
        final List<Furnace> furnaces = new ArrayList<>(FURNACES);
        for (int index = 0; index < FURNACES; index++) {
            // each furnace has both ores and alternates them, so every furnace is the pathological case
            furnaces.add(new Furnace(Items.RAW_IRON, Items.RAW_GOLD, index));
        }
        return furnaces;
    }

    private static List<SingleRecipeInput> manyInputs(final int count) {
        final List<SingleRecipeInput> inputs = new ArrayList<>(count);
        for (final Item item : BuiltInRegistries.ITEM) {
            if (inputs.size() >= count) {
                break;
            }
            inputs.add(new SingleRecipeInput(new ItemStack(item, 1)));
        }
        assertTrue(inputs.size() == count, "the item registry must hold more than " + count + " items");
        return inputs;
    }

    private static RecipeManager manager() {
        return RegistryHelper.context().datapack().getRecipeManager();
    }

    /**
     * One furnace of the farm: two ore stacks that alternate every tick and refill as they cook.
     */
    private static final class Furnace {

        private final ItemStack first;
        private final ItemStack second;
        private final int slot;
        private int tick;

        Furnace(final Item firstItem, final Item secondItem, final int slot) {
            this.first = new ItemStack(firstItem, 64);
            this.second = new ItemStack(secondItem, 64);
            this.slot = slot;
        }

        void warm() {
            // the count is irrelevant to the recipe, but a warm entry should be a full stack
            this.first.setCount(64);
            this.second.setCount(64);
        }

        ItemStack tick() {
            final ItemStack stack = (this.tick++ & 1) == 0 ? this.first : this.second;
            stack.shrink(1);
            if (stack.isEmpty()) {
                stack.setCount(64);
            }
            return stack;
        }

        @Override
        public String toString() {
            return "slot " + this.slot + ", " + this.first.getCount() + " + " + this.second.getCount() + " ores left";
        }
    }

    /**
     * The vanilla single-slot check, kept as the baseline the cache is compared against.
     *
     * <p>It mirrors {@code RecipeManager.createCheck} before the cache existed: one remembered input, one
     * remembered answer. A tick whose input differs - and with alternating ores every tick differs - has
     * to scan again, which is the work the bounded cache removes.
     */
    private static final class SingleSlotCheck {

        private final RecipeManager manager;
        private int rescans;
        private RecipeHolder<SmeltingRecipe> last;
        private RecipeInput lastInput;

        SingleSlotCheck(final RecipeManager manager) {
            this.manager = manager;
        }

        Optional<RecipeHolder<SmeltingRecipe>> getRecipeFor(final SingleRecipeInput input) {
            if (this.lastInput == null || !same(this.lastInput, input)) {
                this.rescans++;
                this.lastInput = new SingleRecipeInput(input.item().copy());
                this.last = this.manager.getRecipeFor(RecipeType.SMELTING, input, null).orElse(null);
            }
            return Optional.ofNullable(this.last);
        }

        int rescans() {
            return this.rescans;
        }

        private static boolean same(final RecipeInput cached, final SingleRecipeInput live) {
            return ItemStack.isSameItemSameComponents(cached.getItem(0), live.getItem(0));
        }
    }
}
