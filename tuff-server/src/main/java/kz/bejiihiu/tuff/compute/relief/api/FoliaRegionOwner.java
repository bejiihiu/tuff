package kz.bejiihiu.tuff.compute.relief.api;

import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions;
import java.util.Objects;
import kz.bejiihiu.tuff.api.compute.ReliefRequest;
import kz.bejiihiu.tuff.compute.RegionReliefOwner;
import org.bukkit.Bukkit;

/**
 * The Folia side of one relief request: which region it belongs to and how to get back to it.
 *
 * <p>One instance is created per submission and keyed by the region's own id. That is deliberate: the
 * relief service keeps per-owner state and drops it when the last request of that owner finishes, so
 * an identity per region keeps the per-region in-flight cap intact while letting the bookkeeping die
 * with the request. Nothing is cached, so nothing has to be evicted when a region merges away.
 *
 * <p>The result is delivered through the region task queue of the chunk, which is the same call
 * {@code RegionScheduler#execute} makes: it routes by coordinates to whichever region owns them, on
 * the thread that is ticking it, and it needs no plugin. A plugin that was disabled in the meantime
 * is filtered by the submission, not by the scheduler.
 */
final class FoliaRegionOwner implements RegionReliefOwner {

    private final TickRegions.TickRegionData region;
    private final Thread thread;
    private final int chunkX;
    private final int chunkZ;

    private FoliaRegionOwner(
        final TickRegions.TickRegionData region,
        final Thread thread,
        final int chunkX,
        final int chunkZ
    ) {
        this.region = region;
        this.thread = thread;
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
    }

    /**
     * Resolves the region that owns a request's location from the thread that is ticking it.
     *
     * @param request request whose world and chunk coordinates identify the region
     * @return the owner of that region, never {@code null}
     * @throws NullPointerException  if {@code request} is {@code null}
     * @throws IllegalStateException if the caller is not ticking the region that owns the location
     */
    static RegionReliefOwner of(final ReliefRequest<?, ?> request) {
        Objects.requireNonNull(request, "request");
        final Thread current = Thread.currentThread();
        final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region =
            TickRegionScheduler.getCurrentRegion();
        if (region == null) {
            throw new IllegalStateException(
                "relief requests must be submitted from the region thread that owns the location, but "
                    + current.getName() + " is not ticking a region"
            );
        }
        final int chunkX = request.chunkX();
        final int chunkZ = request.chunkZ();
        if (!Bukkit.isOwnedByCurrentRegion(request.world(), chunkX, chunkZ)) {
            throw new IllegalStateException(
                "the region ticking on " + current.getName() + " does not own " + request.world() + " at chunk "
                    + chunkX + ", " + chunkZ + "; submit relief work from the region that owns the location"
            );
        }
        final TickRegions.TickRegionData data = region.getData();
        if (data == null) {
            throw new IllegalStateException(
                "the region ticking on " + current.getName() + " has no tick data; it is not accepting work"
            );
        }
        return new FoliaRegionOwner(data, current, chunkX, chunkZ);
    }

    @Override
    public Thread thread() {
        return this.thread;
    }

    @Override
    public boolean isCurrent(final long epoch) {
        // the snapshot version is the request's own business (a submission carries it); this owner only
        // knows whether there is still a region to deliver to
        return !this.isStopped();
    }

    @Override
    public boolean isStopped() {
        // a halted or de-scheduled region is one the scheduler will not hand another tick to, which is
        // as close to "gone" as the regionizer lets an outside caller see. a region that merged away
        // still answers false here; the delivery routes by chunk coordinates to whoever owns them now
        // and the relief service drops the result when the thread it lands on is not the submitter's
        return this.region.getRegionSchedulingHandle().isMarkedAsNonSchedulable();
    }

    @Override
    public void runOnOwner(final Runnable task) {
        RegionizedServer.getInstance().taskQueue.queueTickTaskQueue(this.region.world, this.chunkX, this.chunkZ, task);
    }

    @Override
    public boolean equals(final Object other) {
        return other instanceof FoliaRegionOwner owner && owner.region.id == this.region.id;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(this.region.id);
    }

    @Override
    public String toString() {
        return "FoliaRegionOwner{region=" + this.region.id + ", chunk=" + this.chunkX + ", " + this.chunkZ + '}';
    }
}
