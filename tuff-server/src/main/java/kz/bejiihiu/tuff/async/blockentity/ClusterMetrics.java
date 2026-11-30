package kz.bejiihiu.tuff.async.blockentity;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counters of the hopper cluster path.
 *
 * <p>They answer the four questions an operator asks: how many clusters the region found, how many of
 * them actually produced a timeline, why the rest stayed vanilla, and what the timeline applied. The
 * fingerprint cost is kept as a total so it can be divided by the number of validations on a profile.
 *
 * <p>Written from region threads, read from the command thread, so every counter is an adder.
 */
public final class ClusterMetrics {

    private static final ClusterMetrics INSTANCE = new ClusterMetrics();

    private final LongAdder clustersSeen = new LongAdder();
    private final LongAdder clustersSimulated = new LongAdder();
    private final Map<ClusterRefusal, LongAdder> refusals = new EnumMap<>(ClusterRefusal.class);
    private final LongAdder plansApplied = new LongAdder();
    private final LongAdder logEntries = new LongAdder();
    private final LongAdder ticksSaved = new LongAdder();
    private final LongAdder fingerprintNanos = new LongAdder();
    private final LongAdder fingerprintChecks = new LongAdder();
    private final LongAdder reliefWindows = new LongAdder();
    private final LongAdder failures = new LongAdder();

    private ClusterMetrics() {
        for (final ClusterRefusal reason : ClusterRefusal.values()) {
            this.refusals.put(reason, new LongAdder());
        }
    }

    static void seen(final int clusters) {
        INSTANCE.clustersSeen.add(clusters);
    }

    static void simulated() {
        INSTANCE.clustersSimulated.increment();
    }

    static void refused(final ClusterRefusal reason) {
        INSTANCE.refusals.get(reason).increment();
    }

    static void applied(final int entries, final int members) {
        INSTANCE.plansApplied.increment();
        INSTANCE.logEntries.add(entries);
        INSTANCE.ticksSaved.add(members);
    }

    static void fingerprint(final long nanos) {
        INSTANCE.fingerprintChecks.increment();
        INSTANCE.fingerprintNanos.add(nanos);
    }

    static void reliefWindow(final boolean planned) {
        if (planned) {
            INSTANCE.reliefWindows.increment();
        }
    }

    static void failed() {
        INSTANCE.failures.increment();
    }

    /**
     * Reads the counters.
     *
     * @return one snapshot for the report
     */
    static Snapshot snapshot() {
        final Map<ClusterRefusal, Long> byReason = new EnumMap<>(ClusterRefusal.class);
        for (final Map.Entry<ClusterRefusal, LongAdder> entry : INSTANCE.refusals.entrySet()) {
            byReason.put(entry.getKey(), entry.getValue().sum());
        }
        return new Snapshot(
            INSTANCE.clustersSeen.sum(),
            INSTANCE.clustersSimulated.sum(),
            byReason,
            INSTANCE.plansApplied.sum(),
            INSTANCE.logEntries.sum(),
            INSTANCE.ticksSaved.sum(),
            INSTANCE.fingerprintNanos.sum(),
            INSTANCE.fingerprintChecks.sum(),
            INSTANCE.reliefWindows.sum(),
            INSTANCE.failures.sum()
        );
    }

    /**
     * Renders the block {@code /tuff compute consumers} prints for this path.
     *
     * @return the report line
     */
    public static List<String> reportLines() {
        return snapshot().lines();
    }

    /**
     * One reading of the counters.
     *
     * @param clustersSeen       clusters built by discovery
     * @param clustersSimulated  clusters that produced a plan
     * @param refusals           refusals, by reason
     * @param plansApplied       timeline offsets applied
     * @param logEntries         mutations applied
     * @param ticksSaved         member ticks skipped by an applied offset
     * @param fingerprintNanos   total time spent validating fingerprints
     * @param fingerprintChecks  fingerprint validations
     * @param reliefWindows      relief windows that planned at least one cluster
     * @param failures           throws out of the hook
     */
    record Snapshot(
        long clustersSeen,
        long clustersSimulated,
        Map<ClusterRefusal, Long> refusals,
        long plansApplied,
        long logEntries,
        long ticksSaved,
        long fingerprintNanos,
        long fingerprintChecks,
        long reliefWindows,
        long failures
    ) {

        /**
         * Renders the line the command prints under the consumer table.
         *
         * @return the report line
         */
        List<String> lines() {
            long totalRefused = 0L;
            for (final Long count : this.refusals.values()) {
                totalRefused += count;
            }
            return List.of(
                "  hopper clusters: " + this.clustersSeen + " cluster(s) seen, "
                    + this.clustersSimulated + " simulated, "
                    + totalRefused + " refused (" + this.describeRefusals() + "), "
                    + this.plansApplied + " plan tick(s) / " + this.logEntries + " log entrie(s) applied, "
                    + this.ticksSaved + " hopper tick(s) saved, "
                    + this.fingerprintNanos + " ns fingerprint over " + this.fingerprintChecks + " check(s), "
                    + this.reliefWindows + " relief window(s) used, "
                    + this.failures + " hook failure(s)"
            );
        }

        private String describeRefusals() {
            final StringBuilder out = new StringBuilder();
            for (final ClusterRefusal reason : ClusterRefusal.values()) {
                final long count = this.refusals.getOrDefault(reason, 0L);
                if (count == 0L) {
                    continue;
                }
                if (out.length() > 0) {
                    out.append(", ");
                }
                out.append(String.format(Locale.ROOT, "%d %s", count, reason.label()));
            }
            return out.length() == 0 ? "none" : out.toString();
        }
    }
}
