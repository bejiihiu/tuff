package kz.bejiihiu.tuff.async.paths;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counters of the offloaded path search.
 *
 * <p>Every counter answers an operator question: is work leaving the region ({@code submitted},
 * {@code applied}), why does a request stay inline ({@link Reason}), what does the snapshot cost
 * ({@code sectionsCopied}, {@code sectionsReused}, {@code capturedNanos}), and what does the search
 * cost once it is off the region ({@code searchNanos}).
 *
 * <p>Written from region threads and from compute workers, read from the command thread, so the
 * counters are adders. The search time keeps the last {@value #SEARCH_SAMPLES} samples so the report
 * can show a tail and not only a mean.
 */
public final class PathfindingMetrics {

    /**
     * Search times kept for the percentiles.
     */
    static final int SEARCH_SAMPLES = 1024;

    private final LongAdder submitted = new LongAdder();
    private final LongAdder applied = new LongAdder();
    private final LongAdder deduped = new LongAdder();
    private final LongAdder superseded = new LongAdder();
    private final LongAdder staleDrops = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder capturedNanos = new LongAdder();
    private final LongAdder appliedNanos = new LongAdder();
    private final LongAdder sectionsCopied = new LongAdder();
    private final LongAdder sectionsReused = new LongAdder();
    private final LongAdder capturedBytes = new LongAdder();
    private final LongAdder searches = new LongAdder();
    private final LongAdder searchNanos = new LongAdder();
    private final Map<Reason, LongAdder> inline = new EnumMap<>(Reason.class);
    private final AtomicInteger searchCursor = new AtomicInteger();
    private final long[] searchSamples = new long[SEARCH_SAMPLES];

    /**
     * Creates an empty set of counters.
     */
    public PathfindingMetrics() {
        for (final Reason reason : Reason.values()) {
            this.inline.put(reason, new LongAdder());
        }
    }

    /**
     * Records that one search was handed to the pool.
     */
    void submit() {
        this.submitted.increment();
    }

    /**
     * Records that one computed search was installed on its navigation.
     *
     * @param regionNanos time the region spent on the snapshot and on the apply
     */
    void apply(final long regionNanos) {
        this.applied.increment();
        this.appliedNanos.add(regionNanos);
    }

    /**
     * Records a request that was answered by a search already in flight for the same target.
     */
    void dedup() {
        this.deduped.increment();
    }

    /**
     * Records a search that was replaced by a newer request of the same navigation.
     */
    void supersede() {
        this.superseded.increment();
    }

    /**
     * Records a computed search that no longer described its navigation.
     */
    void staleDrop() {
        this.staleDrops.increment();
    }

    /**
     * Records a search the pool could not compute.
     */
    void failed() {
        this.failed.increment();
    }

    /**
     * Records the time one worker spent searching.
     *
     * @param nanos execution time of the search, without the queue wait
     */
    void searched(final long nanos) {
        this.searchNanos.add(nanos);
        this.searches.increment();
        final int slot = this.searchCursor.getAndIncrement();
        // a plain write per slot: the report only needs a recent picture, not an exact sequence
        this.searchSamples[slot & (SEARCH_SAMPLES - 1)] = nanos;
    }

    /**
     * Records that one request stayed on the region.
     *
     * @param reason why the search was not moved
     */
    void inline(final Reason reason) {
        this.inline.get(reason).increment();
    }

    /**
     * Records the cost of one snapshot.
     *
     * @param nanos   time the region spent copying sections
     * @param copied  sections copied for this request
     * @param reused  sections taken from the cache
     * @param bytes   estimated size of the copied sections
     */
    void captured(final long nanos, final int copied, final int reused, final long bytes) {
        this.capturedNanos.add(nanos);
        this.sectionsCopied.add(copied);
        this.sectionsReused.add(reused);
        this.capturedBytes.add(bytes);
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
        final long searchesDone = this.searches.sum();
        final int sampled = (int) Math.min(searchesDone, SEARCH_SAMPLES);
        final long[] samples = new long[sampled];
        if (sampled == SEARCH_SAMPLES) {
            // the ring is full, so every slot holds a sample
            System.arraycopy(this.searchSamples, 0, samples, 0, SEARCH_SAMPLES);
            Arrays.sort(samples);
        } else if (sampled > 0) {
            // below one lap the samples sit at the start of the ring, in order
            System.arraycopy(this.searchSamples, 0, samples, 0, sampled);
            Arrays.sort(samples);
        }
        return new Snapshot(
            this.submitted.sum(),
            this.applied.sum(),
            inlineByReason,
            this.deduped.sum(),
            this.superseded.sum(),
            this.staleDrops.sum(),
            this.failed.sum(),
            this.capturedNanos.sum(),
            this.appliedNanos.sum(),
            this.sectionsCopied.sum(),
            this.sectionsReused.sum(),
            this.capturedBytes.sum(),
            searchesDone,
            this.searchNanos.sum(),
            samples
        );
    }

    /**
     * Why a request was searched on the region instead of on the pool.
     */
    public enum Reason {

        /**
         * No compute engine is running, or its consumer is not registered.
         */
        NO_ENGINE("no engine"),

        /**
         * The call is not on the thread that owns the mob and the whole search cube.
         */
        NOT_OWNED("not the owning thread"),

        /**
         * The cube the search may read touches a chunk this region does not own, so a worker could
         * not be given a consistent copy of it.
         */
        CROSS_REGION("cross region"),

        /**
         * The search cube is larger than a snapshot is allowed to be.
         */
        OVERSIZE("oversize"),

        /**
         * The evaluator is not one of the built-in ones, so its search state cannot be rebuilt on a
         * worker.
         */
        CUSTOM_EVALUATOR("custom evaluator"),

        /**
         * The snapshot budget is spent: copying this cube would evict or exceed the section cache.
         */
        SNAPSHOT_BUDGET("snapshot budget"),

        /**
         * The search itself is disabled for this request because the caller is already inside an
         * inline re-search.
         */
        INLINE("inline request"),

        /**
         * The pool refused the submission: queue full, consumer limit, shutting down.
         */
        REFUSED("refused"),

        /**
         * A finished search no longer described its navigation: the target moved, the mob was removed,
         * the world border moved or the result aged out.
         */
        STALE("stale");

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
     * @param submitted      searches handed to the pool
     * @param applied        computed searches installed on the region
     * @param inline         requests that stayed on the region, by reason
     * @param deduped        requests answered by a search already in flight
     * @param superseded     searches replaced by a newer request of the same navigation
     * @param staleDrops     computed searches dropped because they no longer described the navigation
     * @param failed         searches the pool could not compute
     * @param capturedNanos  time the regions spent copying sections
     * @param appliedNanos   time the regions spent validating and installing
     * @param sectionsCopied sections copied into snapshots
     * @param sectionsReused sections taken from the cache
     * @param capturedBytes  estimated size of the copied sections
     * @param searches       searches the workers executed
     * @param searchNanos    time the workers spent searching
     * @param searchSamples  sorted search times of the most recent searches
     */
    public record Snapshot(
        long submitted,
        long applied,
        Map<Reason, Long> inline,
        long deduped,
        long superseded,
        long staleDrops,
        long failed,
        long capturedNanos,
        long appliedNanos,
        long sectionsCopied,
        long sectionsReused,
        long capturedBytes,
        long searches,
        long searchNanos,
        long[] searchSamples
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
                "  pathfinding: " + this.submitted + " submitted, " + this.applied + " applied, "
                    + this.staleDrops + " stale dropped, " + this.deduped + " deduped, "
                    + this.superseded + " superseded, " + inlineTotal + " inline (" + this.describeInline() + ")",
                "    search p50 " + this.millis(this.percentile(50)) + " / p95 " + this.millis(this.percentile(95))
                    + " over " + this.searches + " search(es), " + this.capturedNanos / 1000L
                    + " us capturing / " + this.appliedNanos / 1000L + " us applying on the region, " + this.sectionsCopied
                    + " section(s) copied / " + this.sectionsReused + " reused, "
                    + this.capturedBytes / 1024L + " KiB captured" + (this.failed == 0L ? "" : ", " + this.failed + " failed")
            );
        }

        private long percentile(final int percent) {
            if (this.searchSamples.length == 0) {
                return 0L;
            }
            // nearest rank: the smallest sample that at least this share of the run is below
            final int rank = (int) Math.ceil(this.searchSamples.length * (percent / 100.0d)) - 1;
            final int index = Math.max(0, Math.min(this.searchSamples.length - 1, rank));
            return this.searchSamples[index];
        }

        private String millis(final long nanos) {
            return String.format(Locale.ROOT, "%.3f ms", nanos / 1_000_000.0d);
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
