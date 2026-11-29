package kz.bejiihiu.tuff.threads.bootstrap;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import kz.bejiihiu.tuff.threads.DegradedReason;
import kz.bejiihiu.tuff.threads.PoolSnapshot;
import kz.bejiihiu.tuff.threads.PoolSpec;
import kz.bejiihiu.tuff.threads.RegionPoolMetrics;
import kz.bejiihiu.tuff.threads.ResourceSnapshot;
import kz.bejiihiu.tuff.threads.SheddingReport;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.kairos.KairosSnapshot;
import kz.bejiihiu.tuff.threads.pressure.TickPressureController;
import kz.bejiihiu.tuff.threads.pressure.TickPressureMonitor;
import kz.bejiihiu.tuff.threads.pressure.TickPressureSnapshot;
import org.jspecify.annotations.Nullable;

/**
 * Turns the thread layer's status into the lines {@code /tuff threads} prints.
 *
 * <p>Plain text and free of server state, so every branch - failed, running, no snapshot yet - can be
 * tested without a server. The command adds colour; this class owns the wording.
 *
 * <p>Coverage is printed as the registered integration level, not as a promise: {@code L1} means observed
 * only, and the summary's degraded reasons say why a pool is not managed. Queue depth is left out on
 * purpose - observe-only pools report {@code -1} until their owner exposes it, and a printed "0" would
 * look like an empty queue.
 *
 * <p>The report is a pure function of a status the refresher already measured, so it is safe to build on
 * the global region tick thread Folia runs console commands on. When there is no sample yet it says so
 * instead of printing an empty table.
 */
public final class ThreadsReport {

    private static final String INDENT = "  ";

    private ThreadsReport() {
    }

    /**
     * Builds the summary shown by {@code /tuff threads}.
     *
     * @param status current bootstrap status
     * @return the report lines, or the reason there is nothing to report
     */
    public static List<String> overview(final ThreadsStatus status) {
        return switch (status.state()) {
            case NOT_INITIALISED -> notRunning(status, "The Tuff thread layer has not been initialized yet.");
            case FAILED -> notRunning(status,
                "The Tuff thread layer failed to start; the server is running without it.");
            case RUNNING -> running(status);
        };
    }

    /**
     * Builds the report of a layer that is not running, keeping the Kairos fund visible.
     *
     * <p>Kairos does not depend on the thread layer: it keeps its own tick fund and its own supervisor.
     * A failed or not-yet-started layer therefore still has to show the fund, otherwise the operator
     * loses the one view of the scheduler that is actually running.
     *
     * @param status   current bootstrap status
     * @param headline one sentence about the layer itself
     * @return the report lines
     */
    private static List<String> notRunning(final ThreadsStatus status, final String headline) {
        final List<String> lines = new ArrayList<>(3);
        lines.add(headline);
        if (status.state() == ThreadsStatus.State.FAILED) {
            lines.add(INDENT + "The cause is in the server log, look for the \"Tuff/Threads\" logger.");
        }
        final @Nullable KairosSnapshot kairos = status.kairos();
        if (kairos != null) {
            lines.add(INDENT + describeKairos(kairos));
        }
        return List.copyOf(lines);
    }

    private static List<String> running(final ThreadsStatus status) {
        final @Nullable ResourceSnapshot snapshot = status.snapshot();
        final @Nullable ThreadManagementSettings settings = status.settings();
        if (snapshot == null || settings == null) {
            final List<String> warming = new ArrayList<>(3);
            warming.add("Tuff thread layer: warming up (no sample yet).");
            warming.add(INDENT + "The refresher takes one pass per second; run the command again in a moment.");
            if (settings != null) {
                warming.add(INDENT + describeScheduler(status, settings));
            }
            return List.copyOf(warming);
        }

        final List<String> lines = new ArrayList<>();
        // the header is the configuration's statement, not the measured coverage: the refresher's
        // service pool is L2 because the manager creates that thread, and calling that "managed" would
        // tell an operator that Folia's region ticks are managed when they are not
        lines.add("Tuff thread layer: running, some pools managed");
        lines.add(INDENT + "cores: " + snapshot.usableCores() + " usable after the reserve, "
            + snapshot.reservedCores() + " reserved; " + snapshot.totalThreads()
            + " registered thread(s) (peak " + snapshot.peakThreads() + ')');
        lines.add(INDENT + "reserve: " + describeShedding(snapshot.shedding()));
        lines.add(INDENT + "sample: taken " + describeAge(status.sampleAgeMillis()));
        lines.add(INDENT + "pools: " + snapshot.pools().size() + " registered");

        final int width = idWidth(snapshot.pools());
        for (final PoolSnapshot pool : snapshot.pools()) {
            lines.add(describePool(pool, width));
            lines.addAll(describeRegions(pool));
        }
        if (snapshot.pools().isEmpty()) {
            if (!settings.metrics().perPool()) {
                lines.add(INDENT + INDENT + "the pool list is off (thread-management.metrics.per-pool: false); "
                    + "the totals and the thread list are still published");
            } else {
                lines.add(INDENT + INDENT + "no pool is registered");
            }
        }

        lines.add(INDENT + describePressure(status));
        lines.add(INDENT + describeScheduler(status, settings));
        lines.add(INDENT + "degraded: " + describeReasons(snapshot.degradedReasons()));
        final List<String> limitations = describeLimitations(snapshot.degradedReasons());
        if (!limitations.isEmpty()) {
            lines.add(INDENT + "limitation: " + String.join("; ", limitations));
        }
        lines.add(INDENT + "unknown threads: " + describeUnregistered(status.unregisteredThreads()));
        lines.add(INDENT + "settings: reserve " + settings.resources().reserveCores() + " core(s), region scheduler "
            + formatScheduler(settings.regionExecution().scheduler())
            + ", region threads " + describeCount(settings.regionExecution().threads())
            + "; changes take effect after a restart");
        return List.copyOf(lines);
    }

    private static String describePool(final PoolSnapshot pool, final int width) {
        final PoolSpec spec = pool.spec();
        final StringBuilder out = new StringBuilder(INDENT).append(INDENT);
        out.append(pad(spec.id().value(), width)).append("  ").append(pool.coverage());
        out.append("  alive ").append(pool.aliveThreads());
        out.append("  active ").append(describeCount(pool.activeThreads()));
        out.append("  idle ").append(describeCount(pool.idleThreads()));
        if (pool.cpuLoad() >= 0.0d) {
            out.append("  cpu ").append(Math.round(pool.cpuLoad() * 100.0d)).append('%');
        }
        return out.toString();
    }

    /**
     * Describes the region tick health of a pool, when the probe reported any.
     *
     * <p>Two lines on purpose: the first is the one an operator scans for ("is a region late?"), the
     * second carries the detail that explains it. A pool that does not tick regions, or a pass that could
     * not read them, prints nothing at all - an empty "regions 0" line on the chunk pool would be noise.
     *
     * @param pool pool snapshot
     * @return the lines to add, empty when there is nothing to say
     */
    private static List<String> describeRegions(final PoolSnapshot pool) {
        final Optional<RegionPoolMetrics> metrics = pool.regionMetrics();
        if (metrics.isEmpty()) {
            return List.of();
        }
        final RegionPoolMetrics region = metrics.get();
        final String headline = INDENT + INDENT
            + "regions " + region.regions()
            + " / avg MSPT " + describeMspt(region.averageMspt5s())
            + " / min TPS " + describeTps(region.minimumTps())
            + " / lag " + Math.round(region.lagFraction() * 100.0d) + "% ("
            + region.laggingRegions() + " of " + region.regions() + ')';
        final String detail = INDENT + INDENT
            + "ticks: 5s max " + describeMspt(region.maximumMspt5s())
            + ", 15s avg " + describeMspt(region.averageMspt15s())
            + " max " + describeMspt(region.maximumMspt15s())
            + "; entities " + region.entities()
            + " / players " + region.players()
            + " / chunks " + region.chunks();
        return List.of(headline, detail);
    }

    private static String describeMspt(final double millis) {
        return millis < 0.0d ? "unknown" : String.format(Locale.ROOT, "%.1f ms", millis);
    }

    private static String describeTps(final double tps) {
        return tps < 0.0d ? "unknown" : String.format(Locale.ROOT, "%.1f", tps);
    }

    /**
     * Describes the active region scheduler and, under Kairos, the state of its fund.
     *
     * <p>EDF and work stealing get an honest "no fund telemetry" instead of invented numbers: they have
     * no fund, no supervisor and no wait queue this layer can read. Under Kairos the line carries the
     * same fund, queue and supervisor facts as {@code /tuff scheduler}, condensed to one line because
     * this command is about threads.
     *
     * @param status   current status, carrying the optional Kairos snapshot
     * @param settings effective settings, naming the configured scheduler
     * @return the line, without the leading indent
     */
    private static String describeScheduler(final ThreadsStatus status, final ThreadManagementSettings settings) {
        final @Nullable KairosSnapshot kairos = status.kairos();
        if (kairos != null) {
            return describeKairos(kairos);
        }
        final ThreadManagementSettings.RegionScheduler configured = settings.regionExecution().scheduler();
        if (configured == ThreadManagementSettings.RegionScheduler.KAIROS) {
            return "scheduler: kairos - selected, but the scheduler has not started (see the startup log)";
        }
        return "scheduler: " + formatScheduler(configured) + " - no fund telemetry (Kairos only)";
    }

    /**
     * Condenses a Kairos snapshot into the one scheduler line this report prints.
     *
     * @param kairos fund snapshot, never {@code null}
     * @return the line, without the leading indent
     */
    private static String describeKairos(final KairosSnapshot kairos) {
        return "scheduler: kairos - elastic fund "
            + kairos.liveThreads() + '/' + kairos.maxThreads() + " live/max (min " + kairos.minThreads()
            + ", target " + kairos.targetThreads() + "), queued " + kairos.queuedTicks()
            + ", overdue " + kairos.overdueTicks() + ", supervisor "
            + kairos.supervisor().name().toLowerCase(Locale.ROOT) + ", status "
            + kairos.status().name().toLowerCase(Locale.ROOT);
    }

    /**
     * Describes the compute pool's tick pressure decision.
     *
     * <p>One line, always printed while the layer runs. The line carries the decision's reason so a
     * reserve that sits at its ceiling does not look like a stuck controller, and it says what
     * actually happened to the reserve: a fixed worker count or an unbound pool is named as such
     * instead of borrowing the word "applied".
     *
     * @param status current status
     * @return the line, without the leading indent
     */
    private static String describePressure(final ThreadsStatus status) {
        final @Nullable TickPressureSnapshot pressure = status.pressure();
        if (pressure == null) {
            return "pressure: enabled, no pass happened yet";
        }
        if (!pressure.signal().measured()) {
            return "pressure: enabled, waiting for a region reading"
                + (pressure.application() == TickPressureSnapshot.Application.UNBOUND
                    ? "; no managed compute pool is bound" : "");
        }
        final String state = pressure.state() == TickPressureController.State.PRESSURE ? "yielding" : "normal";
        return "pressure: " + state
            + ", reserve " + pressure.reserve() + " of " + pressure.maxReserve() + " core(s)"
            + ", " + TickPressureMonitor.describeApplication(pressure)
            + ", " + pressure.usableCores() + " usable"
            + "; lag " + Math.round(pressure.signal().lagFraction() * 100.0d) + '%'
            + ", min TPS " + describeTps(pressure.signal().minimumTps())
            + ", max MSPT " + describeMspt(pressure.signal().maximumMspt())
            + " (" + pressure.reason().name() + ')';
    }

    /**
     * Describes the critical reserve and the load shedding state in one line.
     *
     * <p>The controller's report already spells out the numbers, the pools and why it is dormant, so it
     * is printed as is.
     *
     * @param shedding report carried by the snapshot
     * @return the line body
     */
    private static String describeShedding(final SheddingReport shedding) {
        return shedding.summary();
    }

    private static int idWidth(final List<PoolSnapshot> pools) {
        int width = 1;
        for (final PoolSnapshot pool : pools) {
            width = Math.max(width, pool.id().value().length());
        }
        return width;
    }

    private static String pad(final String value, final int width) {
        return value.length() >= width ? value : value + " ".repeat(width - value.length());
    }

    private static String describeCount(final int count) {
        return count < 0 ? "unknown" : Integer.toString(count);
    }

    private static String describeUnregistered(final int count) {
        return count >= 0 ? Integer.toString(count) : "n/a (no sample yet)";
    }

    private static String describeAge(final long millis) {
        if (millis < 0L) {
            return "unknown";
        }
        if (millis < 1_000L) {
            return millis + " ms ago";
        }
        return String.format(Locale.ROOT, "%.1f s ago", millis / 1_000.0d);
    }

    private static String describeReasons(final Collection<DegradedReason> reasons) {
        final List<String> names = new ArrayList<>(reasons.size());
        for (final DegradedReason reason : reasons) {
            if (reason != DegradedReason.SCHEDULER_LIMITATION) {
                names.add(reason.name());
            }
        }
        if (names.isEmpty()) {
            return "none";
        }
        names.sort(null);
        return String.join(", ", names);
    }

    /**
     * Names the reasons that are a physical limit rather than a fault.
     *
     * <p>The region pool is managed at L2, but EDF cannot resize its thread arrays. That is not a
     * degradation: the server works exactly as designed, so the report prints it on its own limitation
     * line and keeps {@code degraded} for actual faults.
     *
     * @param reasons reasons of the thread layer snapshot
     * @return the limitation bodies, empty when there is none
     */
    private static List<String> describeLimitations(final Collection<DegradedReason> reasons) {
        final List<String> limits = new ArrayList<>(1);
        for (final DegradedReason reason : reasons) {
            if (reason == DegradedReason.SCHEDULER_LIMITATION) {
                limits.add(reason.name() + " (the region scheduler cannot resize its thread arrays)");
            }
        }
        return List.copyOf(limits);
    }

    private static String formatScheduler(final ThreadManagementSettings.RegionScheduler scheduler) {
        return scheduler.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }
}
