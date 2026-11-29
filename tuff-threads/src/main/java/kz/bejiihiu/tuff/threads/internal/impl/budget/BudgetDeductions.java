package kz.bejiihiu.tuff.threads.internal.impl.budget;

import java.util.Objects;
import java.util.Set;
import kz.bejiihiu.tuff.threads.PoolId;

/**
 * Threads already claimed before the pools are budgeted.
 *
 * <p>These are the lanes that exist outside the managed budget: region tick threads, chunk generation
 * workers and chunk IO threads. They are subtracted from the headroom before anything else is divided,
 * which is the only honest order: their threads are already running when the first lease is handed out.
 *
 * <p>The numbers come from the live size of each pool, read through its probe. When a pool cannot report
 * yet - the region scheduler is created long after the thread layer starts, and the chunk pools are sized
 * even later - the lane falls back to its configured number and is listed in {@link #provisional()}. The
 * ledger reports that and asks again, and the first reading where every lane answers for itself is the
 * one it keeps.
 *
 * <p>Counts are threads, not cores, matching how the server configures them. A blocking IO thread does
 * not consume a core, so subtracting it is conservative on purpose.
 *
 * @param regionThreads tick threads of the region scheduler, not negative
 * @param chunkThreads  chunk system worker threads, not negative
 * @param ioThreads     chunk system IO threads, not negative
 * @param provisional   lanes whose number is not a live reading yet, empty once every lane reported
 */
public record BudgetDeductions(int regionThreads, int chunkThreads, int ioThreads, Set<PoolId> provisional) {

    /**
     * Validates the deduction set.
     *
     * @throws IllegalArgumentException if a count is negative
     * @throws NullPointerException     if {@code provisional} is {@code null}
     */
    public BudgetDeductions {
        if (regionThreads < 0) {
            throw new IllegalArgumentException("regionThreads must not be negative, got " + regionThreads);
        }
        if (chunkThreads < 0) {
            throw new IllegalArgumentException("chunkThreads must not be negative, got " + chunkThreads);
        }
        if (ioThreads < 0) {
            throw new IllegalArgumentException("ioThreads must not be negative, got " + ioThreads);
        }
        provisional = Set.copyOf(Objects.requireNonNull(provisional, "provisional"));
    }

    /**
     * Creates a deduction set from numbers that are already final.
     *
     * @param regionThreads tick threads of the region scheduler
     * @param chunkThreads  chunk system worker threads
     * @param ioThreads     chunk IO threads
     */
    public BudgetDeductions(final int regionThreads, final int chunkThreads, final int ioThreads) {
        this(regionThreads, chunkThreads, ioThreads, Set.of());
    }

    /**
     * Returns a deduction set that claims nothing.
     *
     * <p>Used before the region scheduler is up and in tests that only care about the ratio arithmetic.
     * Every lane is provisional, so a ledger built from it asks for real numbers as soon as it is read.
     *
     * @return zero deductions, all lanes provisional
     */
    public static BudgetDeductions none() {
        return new BudgetDeductions(0, 0, 0, Set.of(
            PoolId.REGION_EXECUTION, PoolId.CHUNK_WORKER, PoolId.CHUNK_IO
        ));
    }

    /**
     * Checks whether every deduction is a live reading.
     *
     * <p>A settled set is final for the life of the ledger: the pools do not resize their thread counts
     * after creation, so asking again would only produce the same answer with more work.
     *
     * @return {@code true} when no lane is still on its configured fallback
     */
    public boolean settled() {
        return this.provisional.isEmpty();
    }

    /**
     * Returns the sum of the deducted threads.
     *
     * @return threads claimed outside the managed budget, not negative
     */
    public int totalThreads() {
        return this.regionThreads + this.chunkThreads + this.ioThreads;
    }
}
