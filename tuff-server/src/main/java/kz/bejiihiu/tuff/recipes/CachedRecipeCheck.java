package kz.bejiihiu.tuff.recipes;

import java.util.Optional;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeInput;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;

/**
 * A {@code CachedCheck} that shares one bounded cache with every other check of the same recipe type
 * on the same recipe manager.
 *
 * <p>The vanilla check lives in the block entity: one per furnace, one per brewing stand, one per
 * campfire. Its cache is one recipe, so two block entities may not benefit from each other and one
 * block entity with an alternating input never benefits at all. Here the check object stays per block
 * entity but holds no answers: it only points at the shared cache of the manager the level currently
 * resolves to.
 *
 * <p>The manager is resolved on every call because {@code /reload} swaps the whole resource set,
 * including the recipe manager, and the block entities survive that swap. When the resolved manager
 * differs from the one the check was bound to, the check rebinds to the new manager's cache. A check
 * therefore never answers from a recipe set other than the one its level is serving.
 *
 * @param <I> input shape of the recipe type
 * @param <T> recipe type
 */
public final class CachedRecipeCheck<I extends RecipeInput, T extends Recipe<I>> implements RecipeManager.CachedCheck<I, T> {

    private final RecipeType<T> type;

    /**
     * The manager and cache this check used last. Volatile because a block entity may be ticked by a
     * different region thread after the region layout changed.
     */
    private volatile @Nullable Binding<I, T> binding;

    /**
     * Creates a check for one recipe type.
     *
     * @param type recipe type every lookup is restricted to
     */
    public CachedRecipeCheck(final RecipeType<T> type) {
        this.type = type;
    }

    @Override
    public Optional<RecipeHolder<T>> getRecipeFor(final I input, final ServerLevel level) {
        return this.lookup(input, level.recipeAccess(), level);
    }

    /**
     * Looks up one input against an explicit manager.
     *
     * <p>The level bound entry point above only adds the manager resolution; this is the whole cache
     * contract, and it is separate so the rebinding rules can be exercised without a running server.
     *
     * @param input   recipe input to look up
     * @param manager recipe manager to answer from
     * @param level   level handed to the recipes' own {@code matches}, may be {@code null} when the
     *                recipe type never reads it (the tests rely on that)
     * @return the matching recipe, or empty when the current recipe set has none
     */
    Optional<RecipeHolder<T>> lookup(final I input, final RecipeManager manager, final @Nullable Level level) {
        Binding<I, T> current = this.binding;
        if (current == null || current.manager() != manager) {
            current = new Binding<>(manager, RecipeCaches.shared(manager, this.type));
            this.binding = current;
        }
        return current.cache().get(input, manager, level);
    }

    /**
     * The manager and cache a check is bound to at one moment.
     *
     * @param manager recipe manager the cache belongs to
     * @param cache   shared cache of that manager and this check's recipe type
     * @param <I>     input shape of the recipe type
     * @param <T>     recipe type
     */
    private record Binding<I extends RecipeInput, T extends Recipe<I>>(RecipeManager manager, RecipeCache<I, T> cache) {
    }
}
