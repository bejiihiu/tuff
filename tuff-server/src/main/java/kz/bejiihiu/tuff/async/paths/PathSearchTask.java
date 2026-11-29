package kz.bejiihiu.tuff.async.paths;

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import kz.bejiihiu.tuff.compute.ComputeTask;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import org.jspecify.annotations.Nullable;

/**
 * The search itself, on a compute worker.
 *
 * <p>It holds no world, no entity and no region: a snapshot of the sections the search may read, a
 * captured profile of the mob, and an evaluator built for this one search. The A* is vanilla's,
 * untouched; the only additions are the cancellation check the loop already supported and the fact
 * that the profiler is inactive here, so the search time is reported by the path's own counters
 * instead of by the region profiler.
 *
 * <p>A cancelled search still returns its best result, and the caller throws it away. That is cheaper
 * than teaching the loop to unwind, and it keeps the task total: every submission produces a value.
 */
final class PathSearchTask implements ComputeTask<PathSearchResult> {

    private final SnapshotRegion region;
    private final SnapshotPathfindingProfile profile;
    private final NodeEvaluator evaluator;
    private final Set<BlockPos> targets;
    private final float maxPathLength;
    private final int reachRange;
    private final float maxVisitedNodesMultiplier;
    private final int maxVisitedNodes;
    private final boolean captureDebug;
    private final AtomicBoolean cancelled = new AtomicBoolean();

    /**
     * Creates one search.
     *
     * @param region                    snapshot the search reads
     * @param profile                   captured mob the search is for
     * @param evaluator                 evaluator this search owns
     * @param targets                   positions the search is trying to reach
     * @param maxPathLength             longest path the search may build
     * @param reachRange                distance at which a target counts as reached
     * @param maxVisitedNodesMultiplier multiplier of the finder's node budget
     * @param maxVisitedNodes           node budget of the finder
     * @param captureDebug              whether the path should carry debug data
     */
    PathSearchTask(
        final SnapshotRegion region,
        final SnapshotPathfindingProfile profile,
        final NodeEvaluator evaluator,
        final Set<BlockPos> targets,
        final float maxPathLength,
        final int reachRange,
        final float maxVisitedNodesMultiplier,
        final int maxVisitedNodes,
        final boolean captureDebug
    ) {
        this.region = region;
        this.profile = profile;
        this.evaluator = evaluator;
        this.targets = targets;
        this.maxPathLength = maxPathLength;
        this.reachRange = reachRange;
        this.maxVisitedNodesMultiplier = maxVisitedNodesMultiplier;
        this.maxVisitedNodes = maxVisitedNodes;
        this.captureDebug = captureDebug;
    }

    /**
     * Asks the search to stop before its budget runs out.
     *
     * <p>Cooperative: the loop checks between batches of nodes, and a search that already finished
     * returns its result, which the caller then discards.
     */
    void cancel() {
        this.cancelled.set(true);
    }

    @Override
    public PathSearchResult execute() {
        final PathFinder finder = new PathFinder(this.evaluator, this.maxVisitedNodes);
        finder.setCaptureDebug(() -> this.captureDebug);
        finder.setCancelledCheck(this.cancelled::get);
        final long started = System.nanoTime();
        final @Nullable Path path = finder.findPath(
            this.region,
            this.profile,
            this.targets,
            this.maxPathLength,
            this.reachRange,
            this.maxVisitedNodesMultiplier
        );
        return new PathSearchResult(path, System.nanoTime() - started);
    }
}
