package kz.bejiihiu.tuff.async.blockentity;

import kz.bejiihiu.tuff.compute.ComputeTask;

/**
 * The body that runs on a compute worker for one cluster horizon.
 *
 * <p>It owns its snapshot and its scratch containers, reads no live world and returns one plan. The
 * model may throw when a snapshot violates the discovery invariants; the scheduler delivers that as an
 * exceptional future, the region treats it as "no plan" and runs vanilla.
 */
final class ClusterPlanTask implements ComputeTask<ClusterPlan> {

    private final ClusterSnapshot snapshot;
    private final int horizon;

    /**
     * Creates the body of one horizon.
     *
     * @param snapshot immutable cluster snapshot
     * @param horizon  ticks to simulate
     */
    ClusterPlanTask(final ClusterSnapshot snapshot, final int horizon) {
        this.snapshot = snapshot;
        this.horizon = horizon;
    }

    @Override
    public ClusterPlan execute() {
        return ClusterModel.plan(this.snapshot, this.horizon);
    }
}
