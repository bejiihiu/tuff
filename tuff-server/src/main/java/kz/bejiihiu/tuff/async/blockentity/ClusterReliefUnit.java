package kz.bejiihiu.tuff.async.blockentity;

import kz.bejiihiu.tuff.threads.relief.ReliefUnit;
import kz.bejiihiu.tuff.threads.relief.ReliefWindow;

/**
 * The hopper cluster planner as a region relief unit.
 *
 * <p>The trigger calls it on the region thread when that region has been overrunning. Opening a
 * window is the only moment a cluster is captured: the unit discovers what the region has, snapshots
 * a bounded number of clusters and submits their horizons. A calm region never calls it and never
 * pays for a timeline.
 */
public final class ClusterReliefUnit implements ReliefUnit {

    /**
     * Stable id of the unit, used in the trigger output.
     */
    public static final String ID = "block-entities";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public void onWindowOpen(final ReliefWindow window) {
        BlockEntityClusters.windowOpened(window);
    }

    @Override
    public void onWindowClose(final ReliefWindow window) {
        BlockEntityClusters.windowClosed(window);
    }
}
