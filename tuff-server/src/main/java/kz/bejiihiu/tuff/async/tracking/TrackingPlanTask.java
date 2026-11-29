package kz.bejiihiu.tuff.async.tracking;

import kz.bejiihiu.tuff.compute.ComputeTask;

/**
 * One capture, planned on a compute worker.
 *
 * <p>It holds nothing but the capture, so the only object reachable from the worker is the record the
 * region copied out. The result is a fully built plan; the worker never sends, never adopts state and
 * never sees an entity, a player or a connection.
 */
final class TrackingPlanTask implements ComputeTask<TrackingUpdate> {

    private final TrackingInput input;

    /**
     * Wraps one capture.
     *
     * @param input the capture
     */
    TrackingPlanTask(final TrackingInput input) {
        this.input = input;
    }

    @Override
    public TrackingUpdate execute() {
        final long started = System.nanoTime();
        final TrackingUpdate update = TrackingPlanner.plan(this.input);
        TrackingMetrics.planned(System.nanoTime() - started);
        return update;
    }
}
