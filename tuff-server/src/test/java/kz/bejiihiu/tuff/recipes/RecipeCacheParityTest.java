package kz.bejiihiu.tuff.recipes;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.predicates.PotionsPredicate;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.BrewingInput;
import net.minecraft.world.item.crafting.BrewingRecipe;
import net.minecraft.world.item.crafting.CookingBookCategory;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.PlacementInfo;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeInput;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import net.minecraft.world.item.crafting.SmithingRecipe;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.AllFeatures;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cache must answer exactly what the recipe manager would have answered without it.
 *
 * <p>The reference is the manager itself: every comparison is "cached answer equals
 * {@code getRecipeFor(type, input, level)}" for the same input, so a wrong entry cannot hide behind a
 * second cache. Inputs are derived from the recipes of the loaded datapack, which means every recipe
 * type that can be fed a constructible input is compared on a real (matching) input, not only on
 * inputs that miss.
 *
 * <p>The recipes of the cooking, brewing and crafting families never read the level they are handed,
 * so the tests pass {@code null}. If a future recipe starts reading it, the derivation step fails
 * loudly instead of silently comparing two empty answers.
 */
@AllFeatures
@Timeout(240)
class RecipeCacheParityTest {

    /**
     * Recipes sampled per type. Enough to cover the varied shapes of a type (cooking, brewing, shaped
     * and shapeless crafting) without walking all two thousand vanilla recipes three times.
     */
    private static final int SAMPLES_PER_TYPE = 12;

    /**
     * Every lookups of one sweep, so the test can also assert that it saw real answers and not only
     * misses.
     */
    private final Statistics statistics = new Statistics();

    @Test
    void everyRecipeTypeAnswersLikeTheUncachedLookup() {
        final RecipeManager manager = manager();
        final Collection<RecipeType<?>> types = manager.recipes.byType.keySet();
        assertTrue(types.size() > 5, "the loaded datapack must register the vanilla recipe types");

        for (final RecipeType<?> type : types) {
            this.sweepType(manager, type);
        }

        assertTrue(this.statistics.lookups > 100, "the sweep must have compared a meaningful number of lookups");
        assertTrue(this.statistics.answers > 0, "the sweep must have seen recipes match, not only misses");
    }

    @Test
    void aChangedRecipeSetIsNeverAnsweredFromBeforeIt() {
        final RecipeManager manager = manager();
        final SingleRecipeInput barrier = new SingleRecipeInput(new ItemStack(Items.BARRIER));
        final CachedRecipeCheck<SingleRecipeInput, SmeltingRecipe> check = smeltingCheck();

        assertEquals(none(), id(check.lookup(barrier, manager, null)), "a barrier is not smeltable in vanilla");

        final RecipeHolder<SmeltingRecipe> added = smeltingRecipe("tuff:test_barrier", Items.BARRIER);
        manager.recipes.addRecipe(added);
        // the hook of the patched manager: the same instance, a different recipe set
        manager.finalizeRecipeLoading();
        assertEquals(added.id().identifier().toString(), id(check.lookup(barrier, manager, null)),
            "a recipe added at runtime must be visible at once");

        final SingleRecipeInput bedrock = new SingleRecipeInput(new ItemStack(Items.BEDROCK));
        assertEquals(none(), id(check.lookup(bedrock, manager, null)), "bedrock is not smeltable yet");
        final RecipeHolder<SmeltingRecipe> second = smeltingRecipe("tuff:test_bedrock", Items.BEDROCK);
        manager.recipes.addRecipe(second);
        // the overload the reload path uses, after it has feature flags to work with
        manager.finalizeRecipeLoading(FeatureFlags.REGISTRY.allFlags());
        assertEquals(second.id().identifier().toString(), id(check.lookup(bedrock, manager, null)),
            "the reload overload must invalidate just like the runtime one");
    }

    @Test
    void anotherManagerNeverAnswersFromThisOne() {
        final RecipeManager original = manager();
        final RecipeManager second = new RecipeManager(RegistryHelper.context().datapack().fullRegistries().lookup());
        assertNotSame(original, second);
        assertTrue(second.recipes.byKey.size() > 100, "the second manager must hold the vanilla recipes");

        // an item no other test in this class touches, so the two managers can differ only because this
        // test made them differ
        final SingleRecipeInput structure = new SingleRecipeInput(new ItemStack(Items.STRUCTURE_VOID));
        final CachedRecipeCheck<SingleRecipeInput, SmeltingRecipe> check = smeltingCheck();
        assertEquals(none(), id(check.lookup(structure, original, null)));

        final RecipeHolder<SmeltingRecipe> only = smeltingRecipe("tuff:test_only_second", Items.STRUCTURE_VOID);
        second.recipes.addRecipe(only);
        second.finalizeRecipeLoading();

        assertEquals(only.id().identifier().toString(), id(check.lookup(structure, second, null)),
            "a check must rebind when the level resolves another manager");
        assertEquals(none(), id(check.lookup(structure, original, null)),
            "the first manager must not see the second manager's recipe");
        assertEquals(only.id().identifier().toString(), id(check.lookup(structure, second, null)),
            "and it must still answer from the second manager afterwards");
    }

    /**
     * Compares every constructible input of one recipe type against the uncached lookup.
     *
     * <p>The raw cast is the price of iterating a heterogeneous set of recipe types: the cache and the
     * manager are both generic in the input shape, and the type key of the map is a wildcard. Nothing is
     * unchecked at runtime beyond the recipe type itself, which came from the map of that same type.
     *
     * @param manager recipe manager to compare against
     * @param type    recipe type to sweep
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void sweepType(final RecipeManager manager, final RecipeType<?> type) {
        this.sweep(manager, (RecipeType) type, inputsFor(manager, type));
    }

    private <I extends RecipeInput, T extends Recipe<I>> void sweep(
        final RecipeManager manager,
        final RecipeType<T> type,
        final List<RecipeInput> inputs
    ) {
        final CachedRecipeCheck<I, T> check = new CachedRecipeCheck<>(type);
        for (final RecipeInput raw : inputs) {
            @SuppressWarnings("unchecked")
            final I input = (I) raw;
            for (int repeat = 0; repeat < 3; repeat++) {
                final int pass = repeat;
                final Optional<RecipeHolder<T>> cached = check.lookup(input, manager, null);
                final Optional<RecipeHolder<T>> reference = manager.getRecipeFor(type, input, null);
                assertEquals(id(reference), id(cached), () -> "recipe type " + type + ", lookup " + pass + " of " + describe(input));
                this.statistics.count(cached);
            }
        }
    }

    /**
     * Builds inputs that the recipes of one type actually accept, plus two that they must reject.
     *
     * @param manager recipe manager holding the recipes
     * @param type    recipe type to sample
     * @return the inputs to compare, never empty
     */
    private static List<RecipeInput> inputsFor(final RecipeManager manager, final RecipeType<?> type) {
        final Collection<RecipeHolder<?>> recipes = manager.recipes.byType.get(type);
        final List<RecipeInput> inputs = new ArrayList<>(SAMPLES_PER_TYPE + 2);
        int sampled = 0;
        for (final RecipeHolder<?> holder : recipes) {
            if (sampled >= SAMPLES_PER_TYPE) {
                break;
            }
            final @Nullable RecipeInput input = inputFor(holder.value());
            if (input != null) {
                inputs.add(input);
                sampled++;
            }
        }
        addMisses(recipes, inputs);
        return inputs;
    }

    /**
     * Adds inputs the recipes of one type must reject.
     *
     * <p>Misses belong to parity too: an empty answer must stay empty, and it must stay cached as empty.
     * The shape matters - a crafting recipe casts its input to a crafting grid and throws on anything
     * else - so the miss is built in the shape of the type, not in the shape of whatever is handy.
     *
     * @param recipes every recipe of the type
     * @param inputs  input list to append to
     */
    private static void addMisses(final Collection<RecipeHolder<?>> recipes, final List<RecipeInput> inputs) {
        final ItemStack impossible = new ItemStack(Items.STRUCTURE_VOID);
        final ItemStack other = new ItemStack(Items.JIGSAW);
        for (final RecipeHolder<?> holder : recipes) {
            final Recipe<?> recipe = holder.value();
            if (recipe instanceof CraftingRecipe) {
                inputs.add(CraftingInput.of(1, 1, List.of(impossible)));
                inputs.add(CraftingInput.of(2, 2, List.of(impossible, other, other, impossible)));
                return;
            }
            if (recipe instanceof BrewingRecipe) {
                inputs.add(new BrewingInput(impossible, other));
                return;
            }
            if (recipe instanceof SmithingRecipe) {
                // the smithing input carries four slots and its own type; this sweep leaves it alone
                return;
            }
            inputs.add(new SingleRecipeInput(impossible));
            inputs.add(new SingleRecipeInput(other));
            return;
        }
    }

    /**
     * Builds one input the recipe accepts, or {@code null} when this test cannot construct its shape.
     *
     * @param recipe recipe to build an input for
     * @return a matching input, or {@code null}
     */
    private static @Nullable RecipeInput inputFor(final Recipe<?> recipe) {
        if (recipe instanceof BrewingRecipe brewing) {
            return brewingInput(brewing);
        }
        final PlacementInfo placement = recipe.placementInfo();
        if (placement.isImpossibleToPlace()) {
            return null;
        }
        final List<Ingredient> ingredients = placement.ingredients();
        final int slots = placement.slotsToIngredientIndex().size();
        if (ingredients.size() == 1 && slots == 1) {
            return accepted(recipe, new SingleRecipeInput(firstItem(ingredients.getFirst())));
        }
        return gridInput(recipe, placement, slots);
    }

    /**
     * Tries every legal crafting grid shape that holds the recipe's slot count.
     *
     * <p>A shaped recipe only says which slot wants which ingredient, not how wide the grid is, and the
     * same slot count is a two by one and a one by two grid. The recipe itself rejects the wrong shape,
     * so all of them are tried and the accepted one wins.
     *
     * @param recipe    recipe to build a grid for
     * @param placement placement of its ingredients
     * @param slots     number of grid slots the recipe uses
     * @return a matching grid input, or {@code null}
     */
    private static @Nullable RecipeInput gridInput(final Recipe<?> recipe, final PlacementInfo placement, final int slots) {
        for (int width = 1; width <= 3; width++) {
            if (slots % width != 0) {
                continue;
            }
            final int height = slots / width;
            if (height > 3) {
                continue;
            }
            final List<ItemStack> items = new ArrayList<>(slots);
            for (int slot = 0; slot < slots; slot++) {
                final int ingredient = placement.slotsToIngredientIndex().getInt(slot);
                items.add(ingredient < 0 ? ItemStack.EMPTY : firstItem(placement.ingredients().get(ingredient)));
            }
            final @Nullable RecipeInput accepted = accepted(recipe, CraftingInput.of(width, height, items));
            if (accepted != null) {
                return accepted;
            }
        }
        return null;
    }

    /**
     * Asks the recipe whether it accepts one candidate input.
     *
     * <p>A recipe of another input shape throws while casting, which is an answer too: this recipe is
     * not one the candidate belongs to.
     *
     * @param recipe recipe to ask
     * @param input  candidate input
     * @return the input when the recipe accepts it, otherwise {@code null}
     */
    @SuppressWarnings("unchecked")
    private static @Nullable RecipeInput accepted(final Recipe<?> recipe, final RecipeInput input) {
        try {
            if (((Recipe<RecipeInput>) recipe).matches(input, null)) {
                return input;
            }
        } catch (ClassCastException _) {
            // wrong input shape for this recipe, keep looking
        }
        return null;
    }

    /**
     * Builds a brewing input that its recipe accepts.
     *
     * <p>A potion ingredient is an item plus a potion predicate, and the predicate is what the vanilla
     * bottles carry as a component, so the stack is rebuilt from both halves before it is tested.
     *
     * @param brewing brewing recipe to build an input for
     * @return a matching input, or {@code null}
     */
    private static @Nullable RecipeInput brewingInput(final BrewingRecipe brewing) {
        final ItemStack reagent = firstItem(brewing.getReagent().ingredient());
        for (final ItemStack bottle : potionStacks(brewing)) {
            final BrewingInput candidate = new BrewingInput(bottle, reagent);
            if (brewing.matches(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static List<ItemStack> potionStacks(final BrewingRecipe brewing) {
        final @Nullable PotionsPredicate predicate = brewing.getInput().potions().orElse(null);
        if (predicate == null) {
            return List.of();
        }
        final @Nullable HolderSet<Potion> potions = predicate.potions().orElse(null);
        if (potions == null) {
            return List.of();
        }
        final ItemStack base = firstItem(brewing.getInput().ingredient());
        final List<ItemStack> stacks = new ArrayList<>();
        for (final Holder<Potion> potion : potions) {
            final ItemStack stack = base.copy();
            stack.set(DataComponents.POTION_CONTENTS, new PotionContents(potion));
            stacks.add(stack);
        }
        return stacks;
    }

    private static ItemStack firstItem(final Ingredient ingredient) {
        for (final Holder<Item> item : ingredient.values) {
            return new ItemStack(item);
        }
        return ItemStack.EMPTY;
    }

    private static RecipeHolder<SmeltingRecipe> smeltingRecipe(final String name, final Item input) {
        final SmeltingRecipe recipe = new SmeltingRecipe(
            new Recipe.CommonInfo(true),
            new AbstractCookingRecipe.CookingBookInfo(CookingBookCategory.MISC, ""),
            Ingredient.of(input),
            new ItemStackTemplate(Items.STONE),
            0.1f,
            40
        );
        final ResourceKey<Recipe<?>> key = ResourceKey.create(Registries.RECIPE, Identifier.parse(name));
        return new RecipeHolder<>(key, recipe);
    }

    private static CachedRecipeCheck<SingleRecipeInput, SmeltingRecipe> smeltingCheck() {
        return new CachedRecipeCheck<>(RecipeType.SMELTING);
    }

    private static RecipeManager manager() {
        return RegistryHelper.context().datapack().getRecipeManager();
    }

    private static String none() {
        return "<none>";
    }

    private static String id(final Optional<? extends RecipeHolder<?>> holder) {
        return holder.map(found -> found.id().identifier().toString()).orElseGet(RecipeCacheParityTest::none);
    }

    private static String describe(final RecipeInput input) {
        final StringBuilder out = new StringBuilder(input.size() + " slot(s):");
        for (int index = 0; index < input.size(); index++) {
            final ItemStack stack = input.getItem(index);
            out.append(' ').append(stack.isEmpty() ? "empty" : stack.getItem() + " x" + stack.getCount());
        }
        return out.toString();
    }

    /**
     * Counts how much of a sweep actually compared a real answer.
     */
    private static final class Statistics {

        private int lookups;
        private int answers;

        void count(final Optional<? extends RecipeHolder<?>> result) {
            this.lookups++;
            if (result.isPresent()) {
                this.answers++;
            }
        }
    }
}
