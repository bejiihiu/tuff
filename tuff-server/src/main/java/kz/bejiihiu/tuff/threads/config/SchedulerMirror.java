package kz.bejiihiu.tuff.threads.config;

import io.papermc.paper.configuration.GlobalConfiguration;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import org.jspecify.annotations.Nullable;

/**
 * Read-only mirror of the region scheduler that the server actually runs.
 *
 * <p>{@code paper-global.yml} owns the choice: {@code threaded-regions.scheduler}. There is no second
 * key in {@code config/tuff.yml}, because two files that both claim to select a scheduler eventually
 * disagree, and the one that loses is the one the operator reads in a report.
 *
 * <p>The mirror reads {@link GlobalConfiguration} when the thread configuration is parsed, which is
 * inside the {@code CraftServer} constructor: the region scheduler object already exists at that point,
 * because {@code GlobalConfiguration} creates it while loading ({@code ThreadedRegions.postProcess}
 * calls {@code TickRegions.init}). A configuration read that happens before the server config exists -
 * a unit test, a tool - gets {@link ThreadManagementSettings.RegionScheduler#EDF}, which is the value
 * the server would use with no config file at all.
 */
final class SchedulerMirror {

    private SchedulerMirror() {
    }

    /**
     * Returns the scheduler variant selected in {@code paper-global.yml}.
     *
     * @return the live choice, or EDF when the server configuration is not there yet
     */
    static ThreadManagementSettings.RegionScheduler current() {
        final @Nullable GlobalConfiguration global = GlobalConfiguration.get();
        if (global == null) {
            return ThreadManagementSettings.RegionScheduler.EDF;
        }
        final @Nullable GlobalConfiguration.ThreadedRegions threaded = global.threadedRegions;
        if (threaded == null) {
            return ThreadManagementSettings.RegionScheduler.EDF;
        }
        final @Nullable TickRegionScheduler.SchedulerType type = threaded.scheduler;
        if (type == null) {
            return ThreadManagementSettings.RegionScheduler.EDF;
        }
        return switch (type) {
            case EDF -> ThreadManagementSettings.RegionScheduler.EDF;
            case WORK_STEALING -> ThreadManagementSettings.RegionScheduler.WORK_STEALING;
            case KAIROS -> ThreadManagementSettings.RegionScheduler.KAIROS;
        };
    }
}
