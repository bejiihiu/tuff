# Recipe lookup cache

A furnace, smoker, blast furnace, brewing stand and campfire ask the recipe manager for the same answer
every tick. Vanilla remembers exactly one input per block entity, so two block entities never share an
answer and a single machine with two alternating inputs misses on every tick. Tuff replaces that with a
bounded cache shared by every block entity of the same recipe type on the same recipe manager.

There is nothing to enable and nothing to configure. A server that ticks a furnace uses it.

## What is cached

The cache is keyed by the **recipe manager and the recipe type**, not by the block entity:

| Property | Value |
| --- | --- |
| Unit | one cache per `RecipeManager` and `RecipeType` pair |
| Capacity | 16 inputs per cache, least recently used evicted first |
| Key | the slots' items and components; stack count is not part of it |
| Value | the matching recipe, including "no recipe" |
| Collision handling | the stored input is compared with the live one before the answer is used, so a hash collision costs a scan, never a wrong recipe |
| Managers tracked | 8, least recently used evicted; a running server has one and the rest are reloads |

Stack count is deliberately excluded: a furnace stack loses one item per cook and still asks for the same
recipe. An input shape whose slot list does not describe the whole question is not cached at all — a
crafting grid carries a width and a height, and the same six planks in a 2×3 and a 3×2 grid are different
questions. Only single-input lookups (furnace family, campfire) and two-slot brewing lookups are cached;
everything else goes straight to the recipe manager as before.

## Invalidation

The cache is dropped whenever the recipe set of its manager changes. Both `RecipeManager`
`finalizeRecipeLoading` paths — the runtime add/remove path and the reload path — call
`RecipeCaches.recipesChanged(manager)`, which clears every cache of that manager and bumps an internal
epoch. A scan that started before the change still returns its answer to the caller but is not stored,
so a lookup after the change can never be answered from before it.

`/reload` builds a new recipe manager. A check that is still bound to the old one rebinds on its next
call, which is why block entities survive a reload without holding a stale cache.

Each invalidation writes one line:

```
[Tuff/Recipes] Tuff recipes: dropped 12 cached lookup(s) over 3 recipe type(s) after a recipe change
```

## Counters

The counters are process-wide and cumulative; the snapshot also reports what the caches hold right now.
They are available through `RecipeCaches.snapshot()`:

| Field | Meaning |
| --- | --- |
| `hits` | lookups answered without asking the recipe manager |
| `misses` | lookups that scanned the recipe list (including cached "no recipe" entries) |
| `evictions` | entries dropped because a cache was full |
| `invalidations` | recipe-set changes that dropped entries |
| `entries` | inputs held across every live cache right now |
| `caches` | live per-type caches |
| `capacity` | 16, the per-cache bound |

`RecipeCacheSnapshot#lines()` renders the same numbers as two report lines, and `hitRate()` is
`hits / (hits + misses)`. `/tuff` and `/tuff compute` print them after the lane settings:

```
  recipe cache: 3 cache(s), 12 entry(ies), 16 per recipe type
    6400 hits, 0 misses (100.0%), 0 evictions, 0 invalidations
```

A hit rate that stays near zero on a farm with a stable input is a sign the answer is being invalidated
constantly, which usually means a plugin is changing recipes on every tick rather than once.

## Limits

- **Duplicate recipes.** When two recipes accept the same input, the cache returns the same one
  `RecipeManager#getRecipeFor` would return for a fresh scan. Vanilla's single-slot check could return an
  earlier match from its history; on a data pack with ambiguous recipes the cache is the more stable of
  the two.
- **Runtime mutation.** Invalidation hangs on `finalizeRecipeLoading`. All Bukkit paths
  (`addRecipe`, `removeRecipe`, `clearRecipes`, reload) go through it. A future upstream path that mutates
  the recipe map in place would leave the cache stale; the file is patched, so a merge is the moment to
  re-check.
- **Manager ring.** After more than eight different managers, the oldest leaves the ring. A check bound to
  it keeps working, but it no longer receives invalidations from later runtime changes to that manager.
  A running server rebinds block entities to the live manager on their next lookup, so this is a
  reload-churn edge case, not a steady state.
- **Mutable components.** The key hashes component contents. An item component that mutated in place
  while keeping `equals` could produce a stale answer; the inputs of these block entities are ordinary
  item and potion values.
