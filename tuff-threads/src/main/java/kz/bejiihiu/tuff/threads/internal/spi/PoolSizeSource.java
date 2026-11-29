package kz.bejiihiu.tuff.threads.internal.spi;

import kz.bejiihiu.tuff.threads.PoolId;

/**
 * Reports how many threads a pool really has right now.
 *
 * <p>This is the seam the budget ledger uses to size its deductions: a lane that already runs threads
 * has already claimed cores, so the ledger has to ask the lane itself instead of trusting a number in
 * the configuration file. Pool owners answer it through their {@link PoolProbe}, which is the same
 * reading the metrics layer prints, so the ledger and {@code /tuff threads} can never disagree about how
 * many threads a pool has.
 *
 * <p>The answer is {@link #UNKNOWN} - not zero - when the pool cannot report yet. Early in startup the
 * region scheduler does not exist and the chunk pools have not been sized, and a pool that answers "zero
 * threads" at that moment would make the ledger hand the cores out twice. The ledger treats
 * {@code UNKNOWN} as "use the configured number for now and ask again", which is why the distinction
 * matters.
 */
@FunctionalInterface
public interface PoolSizeSource {

    /**
     * Answer of a pool that cannot report its size yet.
     */
    int UNKNOWN = -1;

    /**
     * Returns the live thread count of a pool.
     *
     * @param pool pool to size
     * @return live threads, at least one, or {@link #UNKNOWN} when the pool cannot report yet
     */
    int threads(PoolId pool);

    /**
     * Returns a source that never knows anything.
     *
     * <p>Used by tests that only care about the ratio arithmetic and by a platform where no pool owner
     * attached a probe: every deduction then falls back to its configured value.
     *
     * @return a source that always answers {@link #UNKNOWN}
     */
    static PoolSizeSource unknown() {
        return _ -> UNKNOWN;
    }
}
