package kz.bejiihiu.tuff.recipes;

import java.util.List;
import java.util.Locale;

/**
 * What the recipe caches have counted so far.
 *
 * <p>Hits and misses are cumulative lookups of the whole process, evictions are entries pushed out at
 * capacity, and invalidations count the recipe-set changes that dropped entries. {@code entries} and
 * {@code caches} are the live picture; the counters keep going across a reload.
 *
 * @param hits          lookups answered without asking the recipe manager
 * @param misses        lookups that had to ask the recipe manager
 * @param evictions     entries dropped because the cache was full
 * @param invalidations recipe-set changes that dropped entries
 * @param entries       inputs held right now, over every live cache
 * @param caches        live per-type caches
 * @param capacity      inputs one cache holds at most
 */
public record RecipeCacheSnapshot(
    long hits,
    long misses,
    long evictions,
    long invalidations,
    int entries,
    int caches,
    int capacity
) {

    /**
     * Counts every lookup.
     *
     * @return hits plus misses
     */
    public long lookups() {
        return this.hits + this.misses;
    }

    /**
     * The share of lookups answered from the cache.
     *
     * @return a value between {@code 0.0} and {@code 1.0}, or {@code 0.0} before the first lookup
     */
    public double hitRate() {
        final long lookups = this.lookups();
        return lookups == 0L ? 0.0d : (double) this.hits / (double) lookups;
    }

    /**
     * Renders the counters for the operator report.
     *
     * @return the lines to print, indented like the rest of the compute report
     */
    public List<String> lines() {
        final String rate = String.format(Locale.ROOT, "%.1f%%", this.hitRate() * 100.0d);
        return List.of(
            "  recipe cache: " + this.caches + " cache(s), " + this.entries + " entry(ies), "
                + this.capacity + " per recipe type",
            "    " + this.hits + " hits, " + this.misses + " misses (" + rate + "), "
                + this.evictions + " evictions, " + this.invalidations + " invalidations"
        );
    }
}
