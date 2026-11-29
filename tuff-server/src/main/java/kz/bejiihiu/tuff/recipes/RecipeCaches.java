package kz.bejiihiu.tuff.recipes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeInput;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * The cache registry: one bounded cache per recipe manager and recipe type, always on.
 *
 * <p>A recipe manager is per resource set, not per world, and {@code /reload} builds a new one. Caches
 * are therefore owned by a manager, not by a level: a check bound to a manager answers from that
 * manager's recipe set, and a reload never has to reach into a block entity. The registry keeps a few
 * managers only, so a long session of reloads cannot grow it.
 *
 * <p>Nothing is configured here. There is no mode and no switch: a server that ticks a furnace gets
 * the cache.
 */
public final class RecipeCaches {

    /**
     * Inputs one cache keeps. A single furnace farm rotates a handful of ore and fuel variants; sixteen
     * covers that with room to spare while staying small enough that a server with thousands of item
     * variants only ever holds the ones its block entities actually asked about.
     */
    public static final int CAPACITY = 16;

    /**
     * Recipe managers the registry keeps caches for. A running server has one; the rest are reloads that
     * still have block entities pointing at them. Bounded so reloads cannot accumulate.
     */
    private static final int MAX_MANAGERS = 8;

    private static final Logger LOGGER = LogManager.getLogger("Tuff/Recipes");
    private static final RecipeCacheTally TALLY = new RecipeCacheTally();
    private static final Map<RecipeManager, Map<RecipeType<?>, RecipeCache<?, ?>>> BY_MANAGER = new LinkedHashMap<>(4, 0.75f, true);

    private RecipeCaches() {
    }

    /**
     * Returns the shared cache of one recipe manager and recipe type, creating it on first use.
     *
     * <p>Called when a check binds to a manager, which happens once per check and again after a reload,
     * never per lookup.
     *
     * @param manager recipe manager the cache answers from
     * @param type    recipe type the cache answers for
     * @param <I>     input shape of the recipe type
     * @param <T>     recipe type
     * @return the shared cache, never {@code null}
     */
    static <I extends RecipeInput, T extends Recipe<I>> RecipeCache<I, T> shared(
        final RecipeManager manager,
        final RecipeType<T> type
    ) {
        synchronized (BY_MANAGER) {
            @Nullable Map<RecipeType<?>, RecipeCache<?, ?>> family = BY_MANAGER.get(manager);
            if (family == null) {
                family = new HashMap<>(4);
                BY_MANAGER.put(manager, family);
                trimManagers();
            }
            @Nullable final RecipeCache<?, ?> existing = family.get(type);
            if (existing != null) {
                @SuppressWarnings("unchecked")
                final RecipeCache<I, T> cache = (RecipeCache<I, T>) existing;
                return cache;
            }
            final RecipeCache<I, T> created = new RecipeCache<>(type, CAPACITY, TALLY);
            family.put(type, created);
            return created;
        }
    }

    /**
     * Drops every cached answer of one recipe manager.
     *
     * <p>This is the invalidation hook of the recipe manager itself: it runs whenever the recipe set of
     * a manager changed in place (a recipe added or removed at runtime) and on the reload path, so a
     * lookup after the change can never be answered from before it.
     *
     * @param manager recipe manager whose recipes changed
     */
    public static void recipesChanged(final RecipeManager manager) {
        final List<RecipeCache<?, ?>> caches;
        synchronized (BY_MANAGER) {
            @Nullable final Map<RecipeType<?>, RecipeCache<?, ?>> family = BY_MANAGER.get(manager);
            if (family == null) {
                // nothing has been cached for this manager yet, which is the normal startup and reload case
                return;
            }
            caches = new ArrayList<>(family.values());
        }
        int dropped = 0;
        for (final RecipeCache<?, ?> cache : caches) {
            dropped += cache.invalidate();
        }
        TALLY.invalidated();
        LOGGER.info(
            "Tuff recipes: dropped {} cached lookup(s) over {} recipe type(s) after a recipe change",
            dropped,
            caches.size()
        );
    }

    /**
     * Reads the counters and the live entry counts.
     *
     * <p>Cumulative for the process; the entry count is what the caches hold right now.
     *
     * @return one consistent snapshot
     */
    public static RecipeCacheSnapshot snapshot() {
        int caches = 0;
        int entries = 0;
        synchronized (BY_MANAGER) {
            for (final Map<RecipeType<?>, RecipeCache<?, ?>> family : BY_MANAGER.values()) {
                caches += family.size();
                for (final RecipeCache<?, ?> cache : family.values()) {
                    entries += cache.size();
                }
            }
        }
        return new RecipeCacheSnapshot(
            TALLY.hits(),
            TALLY.misses(),
            TALLY.evictions(),
            TALLY.invalidations(),
            entries,
            caches,
            CAPACITY
        );
    }

    private static void trimManagers() {
        while (BY_MANAGER.size() > MAX_MANAGERS) {
            final Iterator<RecipeManager> eldest = BY_MANAGER.keySet().iterator();
            eldest.next();
            eldest.remove();
        }
    }
}
