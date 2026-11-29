package kz.bejiihiu.tuff.compute.relief.api;

import kz.bejiihiu.tuff.api.compute.ReliefRequest;
import kz.bejiihiu.tuff.compute.RegionReliefOwner;

/**
 * Resolves the region owner of a request, or refuses the submission.
 *
 * <p>This is the seam that keeps {@link RegionReliefApi} testable: the production resolver reads
 * Folia's tick region of the calling thread, a test resolver attaches a plain executor that stands in
 * for a region thread. An implementation must be safe to call from the submitting thread only, and
 * it must throw rather than guess when the caller does not own the region.
 */
@FunctionalInterface
interface RegionOwnerResolver {

    /**
     * Resolves the owner of the region that owns the request's location.
     *
     * @param request request being submitted
     * @return the owner, never {@code null}
     * @throws IllegalStateException if the caller is not the ticking thread of that region
     */
    RegionReliefOwner resolve(ReliefRequest<?, ?> request);
}
