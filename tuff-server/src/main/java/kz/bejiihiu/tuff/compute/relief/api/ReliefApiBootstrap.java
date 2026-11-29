package kz.bejiihiu.tuff.compute.relief.api;

import java.util.Objects;
import kz.bejiihiu.tuff.api.compute.ReliefApi;
import kz.bejiihiu.tuff.api.compute.TuffCompute;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.RegionRelief;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * Publishes and withdraws the plugin relief API together with the compute engine.
 *
 * <p>Both hooks are called from the compute bootstrap, which owns the engine: {@link #start} right
 * after the scheduler was installed, {@link #stop} before the engine is stopped, so a plugin can
 * never submit relief work into a half-stopped engine.
 *
 * <p>Neither hook throws. A server that could not publish the API runs without it, and plugins fall
 * back to their synchronous path - the engine itself is unaffected.
 */
public final class ReliefApiBootstrap {

    private static final Logger LOGGER = LogManager.getLogger("Tuff/Compute");

    private ReliefApiBootstrap() {
    }

    /**
     * Publishes the relief API of a running scheduler.
     *
     * <p>A scheduler without a relief service, or a second call while an API is already installed, is
     * logged and ignored: the first installation is the one plugins see.
     *
     * @param scheduler the installed compute scheduler
     * @throws NullPointerException if {@code scheduler} is {@code null}
     */
    public static void start(final AsyncComputeScheduler scheduler) {
        Objects.requireNonNull(scheduler, "scheduler");
        final @Nullable RegionRelief relief = scheduler.regionRelief().orElse(null);
        if (relief == null) {
            LOGGER.warn("Tuff compute exposes no region relief service; the plugin relief API stays unavailable");
            return;
        }
        final @Nullable ReliefApi installed = TuffCompute.relief().orElse(null);
        if (installed != null) {
            LOGGER.warn("The plugin relief API is already installed; keeping {}", installed);
            return;
        }
        TuffCompute.installRelief(new RegionReliefApi(relief, FoliaRegionOwner::of));
        LOGGER.info("Tuff region relief is published to plugins (consumer {}, {} request(s) per region in flight)",
            RegionRelief.CONSUMER_ID, relief.metrics().maxInFlightPerRegion());
    }

    /**
     * Removes the published relief API and stops it from accepting submissions.
     *
     * <p>Requests that are already in flight are not cancelled here; they end with the engine. A
     * plugin that kept the instance gets an {@link IllegalStateException} from its next submission.
     */
    public static void stop() {
        final @Nullable ReliefApi installed = TuffCompute.uninstallRelief().orElse(null);
        if (installed instanceof RegionReliefApi api) {
            api.shutdown();
        }
    }
}
