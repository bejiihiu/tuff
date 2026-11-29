/**
 * Bounded recipe caching for the block entities that ask the recipe manager every tick.
 *
 * <p>Vanilla's {@code RecipeManager.CachedCheck} remembers exactly one input. A furnace, brewing stand
 * or campfire that alternates between two inputs (two ore types, a potion and its reagent) misses that
 * single slot on every switch and walks the whole recipe list again. The classes here replace that
 * single slot with a small per-manager, per-recipe-type LRU, so a farm of block entities shares one
 * set of answers instead of one answer each.
 *
 * <p>The cache lives outside the game code: {@code RecipeManager.createCheck} only delegates to
 * {@link kz.bejiihiu.tuff.recipes.CachedRecipeCheck}. Nothing here can change which recipe wins,
 * because an entry is only used after the stored input is compared, item and components, with the
 * live one.
 */
@NullMarked
package kz.bejiihiu.tuff.recipes;

import org.jspecify.annotations.NullMarked;
