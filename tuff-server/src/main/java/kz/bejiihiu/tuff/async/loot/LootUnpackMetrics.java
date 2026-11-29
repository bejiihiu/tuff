package kz.bejiihiu.tuff.async.loot;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counters of the offloaded loot unpack.
 *
 * <p>Every counter answers one question an operator asks about this path: is it being used
 * ({@code submitted}, {@code applied}), why does it fall back ({@link Reason}), and how much time
 * moved off the region ({@code regionNanos} against {@code rollNanos}).
 *
 * <p>{@code staleDrops} and {@code staleFallbacks} are deliberately separate: a computed roll can be
 * dropped and the access can still resubmit instead of rolling inline, so counting the drop as an
 * inline fallback would make the inline numbers lie.
 *
 * <p>Written from region threads and from compute workers, read from the command thread, so the
 * counters are adders.
 */
public final class LootUnpackMetrics {

    private final LongAdder submitted = new LongAdder();
    private final LongAdder applied = new LongAdder();
    private final LongAdder staleDrops = new LongAdder();
    private final LongAdder staleFallbacks = new LongAdder();
    private final LongAdder cancelled = new LongAdder();
    private final LongAdder replayed = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder criteria = new LongAdder();
    private final LongAdder regionNanos = new LongAdder();
    private final LongAdder rollNanos = new LongAdder();
    private final LongAdder rolls = new LongAdder();
    private final Map<Reason, LongAdder> inline = new EnumMap<>(Reason.class);

    /**
     * Creates an empty set of counters.
     */
    public LootUnpackMetrics() {
        for (final Reason reason : Reason.values()) {
            this.inline.put(reason, new LongAdder());
        }
    }

    /**
     * Records that one roll was handed to the pool.
     */
    void submit() {
        this.submitted.increment();
    }

    /**
     * Records that one computed roll was applied to its container.
     *
     * @param regionNanos time the region spent on the snapshot and the apply
     */
    void applied(final long regionNanos) {
        this.applied.increment();
        this.regionNanos.add(regionNanos);
    }

    /**
     * Records that a computed roll arrived too late to describe its container.
     */
    void staleDrop() {
        this.staleDrops.increment();
    }

    /**
     * Records a loot criterion grant this path performed.
     */
    void criteria() {
        this.criteria.increment();
    }

    /**
     * Records a roll that the server dropped because a plugin cancelled the loot event.
     */
    void cancelled() {
        this.cancelled.increment();
    }

    /**
     * Records a roll that had to be repeated on the region because the loot event replaced the loot.
     */
    void replayed() {
        this.replayed.increment();
    }

    /**
     * Records a roll the pool could not compute.
     */
    void failed() {
        this.failed.increment();
    }

    /**
     * Records the time one worker spent rolling.
     *
     * @param nanos execution time of the roll, without the queue wait
     */
    void rolled(final long nanos) {
        this.rollNanos.add(nanos);
        this.rolls.increment();
    }

    /**
     * Records an access that ran the vanilla path on the region.
     *
     * @param reason  why the roll was not moved
     * @param dropped whether this access had already dropped a stale roll, which means the drop is what
     *                forced the inline unpack
     */
    void inline(final Reason reason, final boolean dropped) {
        this.inline.get(reason).increment();
        if (dropped) {
            this.staleFallbacks.increment();
        }
    }

    /**
     * Reads the counters.
     *
     * @return one consistent-enough snapshot for the report
     */
    public Snapshot snapshot() {
        final Map<Reason, Long> inlineByReason = new EnumMap<>(Reason.class);
        for (final Map.Entry<Reason, LongAdder> entry : this.inline.entrySet()) {
            inlineByReason.put(entry.getKey(), entry.getValue().sum());
        }
        return new Snapshot(
            this.submitted.sum(),
            this.applied.sum(),
            inlineByReason,
            this.staleDrops.sum(),
            this.staleFallbacks.sum(),
            this.cancelled.sum(),
            this.replayed.sum(),
            this.failed.sum(),
            this.criteria.sum(),
            this.regionNanos.sum(),
            this.rollNanos.sum(),
            this.rolls.sum()
        );
    }

    /**
     * Why an access ran the vanilla path instead of handing the roll to the pool.
     */
    public enum Reason {

        /**
         * A read without a player: {@code isEmpty}, {@code getItem}, a hopper, a comparator. It needs
         * the contents now, so it cannot wait for a roll.
         */
        NO_PLAYER("no player"),

        /**
         * A second access while a roll of the same container was still being computed.
         */
        IN_FLIGHT("in flight"),

        /**
         * Paper's auto replenish keeps the table attached and resets the seed, so there is no
         * one-shot fill to move.
         */
        REPLENISH("replenish"),

        /**
         * The container seed is {@code 0}, which vanilla reads as "roll with the level random".
         */
        NO_SEED("no seed"),

        /**
         * The table reads the world or an entity, which a worker must not touch.
         */
        CONTEXT("table needs context"),

        /**
         * No compute engine is running, or its consumer is not registered.
         */
        NO_ENGINE("no engine"),

        /**
         * The pool refused the submission: queue full, consumer limit, shutting down.
         */
        REFUSED("refused"),

        /**
         * The worker threw.
         */
        FAILED("roll failed"),

        /**
         * The container implementation has no per container state, so this path cannot track it. Decorated
         * pots are the case: they are a loot container but not a block entity that can hold the state.
         */
        UNSUPPORTED("container type"),

        /**
         * The container moved out from under the snapshot between two reads of the same call: the table
         * is gone or the container has no slots left.
         */
        MOVED("container moved");

        private final String label;

        Reason(final String label) {
            this.label = label;
        }

        /**
         * Returns the label the command prints for this reason.
         *
         * @return a lower case label
         */
        public String label() {
            return this.label;
        }
    }

    /**
     * One reading of the counters.
     *
     * @param submitted      rolls handed to the pool
     * @param applied        computed rolls applied on the region
     * @param inline         accesses that ran the vanilla path, by reason
     * @param staleDrops     rolls dropped because they arrived too late
     * @param staleFallbacks drops that forced the access to roll inline
     * @param cancelled      rolls dropped because the loot event was cancelled
     * @param replayed       rolls the region had to repeat because the event replaced the loot
     * @param failed         rolls the pool could not compute
     * @param criteria       loot criterion grants this path performed
     * @param regionNanos    time the region spent snapshotting and applying
     * @param rollNanos      time the workers spent rolling
     * @param rolls          rolls the workers executed
     */
    public record Snapshot(
        long submitted,
        long applied,
        Map<Reason, Long> inline,
        long staleDrops,
        long staleFallbacks,
        long cancelled,
        long replayed,
        long failed,
        long criteria,
        long regionNanos,
        long rollNanos,
        long rolls
    ) {

        /**
         * Renders the block the command prints under the consumer table.
         *
         * @return the report lines, never empty
         */
        public List<String> lines() {
            long inlineTotal = 0L;
            for (final Long count : this.inline.values()) {
                inlineTotal += count;
            }
            return List.of(
                "  loot unpack: " + this.submitted + " submitted, " + this.applied + " applied, "
                    + inlineTotal + " inline (" + this.describeInline() + "), "
                    + this.staleDrops + " stale dropped (" + this.staleFallbacks + " then inline), "
                    + this.cancelled + " cancelled, " + this.replayed + " replayed, " + this.failed
                    + " failed, " + this.criteria + " criterion(s)",
                "    " + this.regionNanos / 1000L + " us on the region, " + this.rollNanos / 1000L
                    + " us in " + this.rolls + " roll(s), "
                    + (this.rolls == 0L ? 0L : this.rollNanos / this.rolls / 1000L) + " us average per roll"
            );
        }

        private String describeInline() {
            final StringBuilder out = new StringBuilder();
            for (final Reason reason : Reason.values()) {
                final long count = this.inline.getOrDefault(reason, 0L);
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
