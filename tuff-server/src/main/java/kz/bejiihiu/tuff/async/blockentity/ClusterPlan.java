package kz.bejiihiu.tuff.async.blockentity;

import java.util.List;

/**
 * The result of one cluster simulation: one ordered mutation log per simulated tick.
 *
 * <p>{@code offsets.get(i)} is the log for tick {@code firstTick + i}. The region applies exactly one
 * log per region tick, in order, after revalidating the fingerprint. A plan is never replayed: the
 * offset counter only moves forward.
 *
 * @param generation cluster generation the plan was computed for
 * @param firstTick  first simulated region tick
 * @param offsets    per tick mutation logs, in tick order
 */
record ClusterPlan(long generation, long firstTick, List<List<ClusterMutation>> offsets) {

    /**
     * Returns how many ticks this plan covers.
     *
     * @return the number of offsets
     */
    int horizon() {
        return this.offsets.size();
    }
}
