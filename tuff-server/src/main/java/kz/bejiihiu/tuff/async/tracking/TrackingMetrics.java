package kz.bejiihiu.tuff.async.tracking;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counters of the tracking offload.
 *
 * <p>What an operator asks about this path: is it used, why does it stay inline when it does, are
 * plans arriving too late, and how much work actually left the region. The answers are four groups -
 * captures, applications, inline reasons, and the time the pool spent instead of the region.
 *
 * <p>Written from region threads and from compute workers, read from the command thread, so every
 * counter is an adder.
 */
public final class TrackingMetrics {

    private static final TrackingMetrics INSTANCE = new TrackingMetrics();

    private final LongAdder submitted = new LongAdder();

    private final LongAdder applied = new LongAdder();

    private final LongAdder packets = new LongAdder();

    private final LongAdder awaiting = new LongAdder();

    private final LongAdder rejected = new LongAdder();

    private final LongAdder failed = new LongAdder();

    private final LongAdder plans = new LongAdder();

    private final LongAdder planNanos = new LongAdder();

    private final Map<TrackingSubject.Eligibility, LongAdder> inline = new EnumMap<>(TrackingSubject.Eligibility.class);

    private final Map<TrackingSubject.Outcome, LongAdder> stale = new EnumMap<>(TrackingSubject.Outcome.class);

    private TrackingMetrics() {
        for (final TrackingSubject.Eligibility reason : TrackingSubject.Eligibility.values()) {
            this.inline.put(reason, new LongAdder());
        }
        for (final TrackingSubject.Outcome outcome : TrackingSubject.Outcome.values()) {
            this.stale.put(outcome, new LongAdder());
        }
    }

    /**
     * Records that a capture was handed to the pool.
     */
    static void submitted() {
        INSTANCE.submitted.increment();
    }

    /**
     * Records that a plan was applied on the region.
     *
     * @param update the plan
     */
    static void applied(final TrackingUpdate update) {
        INSTANCE.applied.increment();
        INSTANCE.packets.add(update.packets().size());
    }

    /**
     * Records a tick the entity ran on the region because offloading was not possible or not wanted.
     *
     * @param reason why
     */
    static void inline(final TrackingSubject.Eligibility reason) {
        INSTANCE.inline.get(reason).increment();
    }

    /**
     * Records a tick that ran on the region because the plan of the previous tick was still being
     * computed.
     */
    static void awaiting() {
        INSTANCE.awaiting.increment();
    }

    /**
     * Records a capture the pool refused.
     */
    static void rejected() {
        INSTANCE.rejected.increment();
    }

    /**
     * Records a plan the pool failed to produce.
     */
    static void failed() {
        INSTANCE.failed.increment();
    }

    /**
     * Records a plan that arrived but could not be applied.
     *
     * @param outcome why
     */
    static void stale(final TrackingSubject.Outcome outcome) {
        INSTANCE.stale.get(outcome).increment();
    }

    /**
     * Records how long a worker spent planning, and that it produced a plan.
     *
     * <p>This is the only counter of plans: a capture that never came back is a capture, not a plan, and
     * dividing the plan time by captures would understate the average exactly when the pool is failing.
     *
     * @param nanos wall time of one plan
     */
    static void planned(final long nanos) {
        INSTANCE.plans.increment();
        INSTANCE.planNanos.add(nanos);
    }

    /**
     * Reads the counters.
     *
     * @return one snapshot for the report
     */
    static Snapshot snapshot() {
        final Map<TrackingSubject.Eligibility, Long> inlineReasons = new EnumMap<>(TrackingSubject.Eligibility.class);
        for (final Map.Entry<TrackingSubject.Eligibility, LongAdder> entry : INSTANCE.inline.entrySet()) {
            inlineReasons.put(entry.getKey(), entry.getValue().sum());
        }
        final Map<TrackingSubject.Outcome, Long> staleOutcomes = new EnumMap<>(TrackingSubject.Outcome.class);
        for (final Map.Entry<TrackingSubject.Outcome, LongAdder> entry : INSTANCE.stale.entrySet()) {
            staleOutcomes.put(entry.getKey(), entry.getValue().sum());
        }
        return new Snapshot(
            INSTANCE.submitted.sum(),
            INSTANCE.plans.sum(),
            INSTANCE.applied.sum(),
            INSTANCE.packets.sum(),
            INSTANCE.awaiting.sum(),
            INSTANCE.rejected.sum(),
            INSTANCE.failed.sum(),
            INSTANCE.planNanos.sum(),
            inlineReasons,
            staleOutcomes
        );
    }

    /**
     * Renders the block {@code /tuff compute consumers} prints for this path.
     *
     * @return the report lines, never empty
     */
    public static List<String> reportLines() {
        return snapshot().lines();
    }

    /**
     * One reading of the counters.
     *
     * @param submitted   captures handed to the pool
     * @param plans       plans the pool produced - what the average divides by
     * @param applied     plans that became packets
     * @param packets     packets of those plans
     * @param awaiting    ticks that ran on the region because the previous plan was still computing
     * @param rejected    captures the pool refused, or ticks with no pool at all
     * @param failed      plans the pool failed to produce
     * @param planNanos   wall time the workers spent planning
     * @param inline      ticks that ran on the region, by reason
     * @param stale       plans that arrived but could not be applied, by reason
     */
    public record Snapshot(
        long submitted,
        long plans,
        long applied,
        long packets,
        long awaiting,
        long rejected,
        long failed,
        long planNanos,
        Map<TrackingSubject.Eligibility, Long> inline,
        Map<TrackingSubject.Outcome, Long> stale
    ) {

        /**
         * Renders the two lines the command prints under the consumer table.
         *
         * @return the report lines
         */
        public List<String> lines() {
            long inlineTotal = 0L;
            for (final Long count : this.inline.values()) {
                inlineTotal += count;
            }
            long staleTotal = 0L;
            for (final Long count : this.stale.values()) {
                staleTotal += count;
            }
            final long average = this.plans == 0L ? 0L : this.planNanos / this.plans;
            return List.of(
                "  entity tracking: " + this.submitted + " capture(s), " + this.applied + " applied, "
                    + inlineTotal + " inline (" + this.describeInline() + "), " + this.awaiting + " awaiting, "
                    + staleTotal + " stale (" + this.describeStale() + "), " + this.rejected + " rejected, "
                    + this.failed + " failed",
                "    " + this.plans + " plan(s) built off the region, " + this.packets
                    + " packet(s), " + average + " ns per plan on average, " + this.planNanos
                    + " ns moved off the region"
            );
        }

        private String describeInline() {
            final StringBuilder out = new StringBuilder();
            for (final Map.Entry<TrackingSubject.Eligibility, Long> entry : this.inline.entrySet()) {
                if (entry.getValue() == 0L) {
                    continue;
                }
                if (out.length() > 0) {
                    out.append(", ");
                }
                out.append(String.format(Locale.ROOT, "%d %s", entry.getValue(), entry.getKey().label()));
            }
            return out.length() == 0 ? "none" : out.toString();
        }

        private String describeStale() {
            final StringBuilder out = new StringBuilder();
            for (final Map.Entry<TrackingSubject.Outcome, Long> entry : this.stale.entrySet()) {
                if (entry.getValue() == 0L) {
                    continue;
                }
                if (out.length() > 0) {
                    out.append(", ");
                }
                out.append(String.format(Locale.ROOT, "%d %s", entry.getValue(), entry.getKey().label()));
            }
            return out.length() == 0 ? "none" : out.toString();
        }
    }
}
