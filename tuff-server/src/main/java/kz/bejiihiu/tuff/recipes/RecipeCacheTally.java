package kz.bejiihiu.tuff.recipes;

import java.util.concurrent.atomic.LongAdder;

/**
 * The counters of every recipe cache on this server.
 *
 * <p>They are shared instead of per cache so that a reload, which drops whole caches, does not reset
 * what an operator is reading: hits, misses and evictions are cumulative for the process. Adders are
 * cheap enough for the hit path and do not serialise the region threads that share a cache.
 */
final class RecipeCacheTally {

    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final LongAdder evictions = new LongAdder();
    private final LongAdder invalidations = new LongAdder();

    void hit() {
        this.hits.increment();
    }

    void miss() {
        this.misses.increment();
    }

    void evicted() {
        this.evictions.increment();
    }

    void invalidated() {
        this.invalidations.increment();
    }

    long hits() {
        return this.hits.sum();
    }

    long misses() {
        return this.misses.sum();
    }

    long evictions() {
        return this.evictions.sum();
    }

    long invalidations() {
        return this.invalidations.sum();
    }
}
