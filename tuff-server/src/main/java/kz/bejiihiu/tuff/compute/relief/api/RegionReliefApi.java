package kz.bejiihiu.tuff.compute.relief.api;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import kz.bejiihiu.tuff.api.compute.ReliefApi;
import kz.bejiihiu.tuff.api.compute.ReliefHandle;
import kz.bejiihiu.tuff.api.compute.ReliefRequest;
import kz.bejiihiu.tuff.api.compute.ReliefSubmission;
import kz.bejiihiu.tuff.compute.RegionRelief;
import kz.bejiihiu.tuff.compute.RegionReliefOwner;

/**
 * The installed {@link ReliefApi}: one region lookup plus the engine's relief service.
 *
 * <p>Nothing is queued here and nothing is budgeted here. The class resolves the owner of the request
 * and hands the request to {@link ReliefSubmission}, which is the engine's
 * {@code RegionReliefWork}. Every bound that applies to the work - the per-region in-flight cap, the
 * consumer policy, the queue bound, the reserved core - belongs to the {@code region-relief} consumer
 * of the shared engine.
 *
 * <p>The shutdown flag is the only state this class owns. It is set before the engine stops, so a
 * plugin that keeps a reference to the API after the server started shutting down gets a predictable
 * {@link IllegalStateException} instead of a submission that quietly runs inline during teardown.
 */
final class RegionReliefApi implements ReliefApi {

    private final RegionRelief relief;
    private final RegionOwnerResolver regions;
    private final AtomicBoolean shutdown = new AtomicBoolean();

    RegionReliefApi(final RegionRelief relief, final RegionOwnerResolver regions) {
        this.relief = Objects.requireNonNull(relief, "relief");
        this.regions = Objects.requireNonNull(regions, "regions");
    }

    @Override
    public <S, R> ReliefHandle submit(final ReliefRequest<S, R> request) {
        Objects.requireNonNull(request, "request");
        if (this.shutdown.get()) {
            throw new IllegalStateException(
                "the Tuff relief API is shut down; relief request '" + request.label() + "' was not submitted"
            );
        }
        if (!request.plugin().isEnabled()) {
            throw new IllegalStateException(
                "plugin " + request.plugin().getName() + " is not enabled; relief request '"
                    + request.label() + "' was not submitted"
            );
        }
        // throws when the caller is not the ticking thread of the region that owns the location, which
        // is the one thread where the snapshot may be taken and the result may be applied
        final RegionReliefOwner owner = this.regions.resolve(request);
        return ReliefSubmission.start(this.relief, owner, request);
    }

    @Override
    public boolean isShutdown() {
        return this.shutdown.get();
    }

    /**
     * Stops accepting submissions. Requests already in flight are left alone; they end with whatever
     * the engine does with them.
     */
    void shutdown() {
        this.shutdown.set(true);
    }

    @Override
    public String toString() {
        return "RegionReliefApi{shutdown=" + this.shutdown.get() + '}';
    }
}
