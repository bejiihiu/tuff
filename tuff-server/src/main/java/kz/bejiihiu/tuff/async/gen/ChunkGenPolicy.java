package kz.bejiihiu.tuff.async.gen;

import ca.spottedleaf.concurrentutil.util.Priority;
import java.time.Duration;
import java.util.Objects;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.OverflowPolicy;

/**
 * How rented chunk generation presents itself to the compute engine.
 *
 * <p>Two different priority scales meet here. Moonrise schedules stages on its own
 * {@link Priority} ladder, the compute engine on {@link ComputePriority}. The mapping collapses the
 * top four Moonrise levels into {@code CRITICAL} and everything below {@code NORMAL} into
 * {@code HIGH} on purpose: generation is never background work for the compute pool, and a mapping
 * to {@code NORMAL} would let the virtual lane spill a chunk body onto a virtual thread, where it
 * would compete with blocking work instead of running beside it.
 *
 * <p>The concurrency limit is an <em>absolute</em> number of rented bodies, not a share of the
 * pool. That is the accounting contract: {@code chunk-worker} stays a deduction of what Moonrise's
 * own pool holds, while the rented capacity is this consumer and nothing else. A configured whole
 * number wins; {@link #AUTOMATIC} falls back to the live size of Moonrise's worker pool, which is
 * the generation parallelism the server was already sized for.
 *
 * @param consumerId      consumer the rented work is submitted under
 * @param maxConcurrent   absolute number of concurrent rented bodies, or {@link #AUTOMATIC}
 * @param fairShareWeight weight used when the compute dispatcher shares turns between consumers
 */
public record ChunkGenPolicy(String consumerId, int maxConcurrent, double fairShareWeight) {

    /**
     * Consumer id of the rental.
     *
     * <p>Stable: it is the id an operator sees in {@code /tuff compute consumers}, the id the queue
     * is keyed by and the id a configuration override has to name.
     */
    public static final String CONSUMER_ID = "chunk-generation";

    /**
     * Sentinel for "as many rented bodies as Moonrise's own worker pool has".
     */
    public static final int AUTOMATIC = -1;

    /**
     * Fair share weight used unless configured otherwise.
     *
     * <p>The dispatcher shares turns proportionally to this weight while the queue is contended, and
     * generation has to beat background compute work: a chunk that is not generated keeps a player
     * on a loading screen, while a cache refresh can always wait another turn.
     */
    public static final double DEFAULT_FAIR_SHARE_WEIGHT = 2.0d;

    /**
     * Validates the policy.
     *
     * @throws NullPointerException     if the consumer id is {@code null}
     * @throws IllegalArgumentException if the id is blank, the limit is {@code 0} or below anything
     *                                  but {@link #AUTOMATIC}, or the weight is not a positive finite
     *                                  number
     */
    public ChunkGenPolicy {
        Objects.requireNonNull(consumerId, "consumerId");
        if (consumerId.isBlank()) {
            throw new IllegalArgumentException("consumerId must not be blank");
        }
        if (maxConcurrent < AUTOMATIC || maxConcurrent == 0) {
            throw new IllegalArgumentException(
                "maxConcurrent must be positive or " + AUTOMATIC + ", got " + maxConcurrent
            );
        }
        if (!Double.isFinite(fairShareWeight) || fairShareWeight <= 0.0d) {
            throw new IllegalArgumentException("fairShareWeight must be positive, got " + fairShareWeight);
        }
    }

    /**
     * Returns the policy the rental ships with.
     *
     * <p>Automatic limit, a fair share weight that keeps generation ahead of background compute and
     * the generation consumer id.
     *
     * @return the default policy
     */
    public static ChunkGenPolicy defaults() {
        return new ChunkGenPolicy(CONSUMER_ID, AUTOMATIC, DEFAULT_FAIR_SHARE_WEIGHT);
    }

    /**
     * Resolves the configured limit against the live Moonrise worker count.
     *
     * <p>An absolute limit is used as written. {@link #AUTOMATIC} answers the number of Moonrise
     * workers, never below one, which keeps the rented parallelism equal to the parallelism the
     * server was already configured for instead of inventing a new one.
     *
     * @param moonriseWorkers live (or configured) size of Moonrise's worker pool
     * @return the absolute number of concurrent rented bodies, at least {@code 1}
     */
    public int resolveLimit(final int moonriseWorkers) {
        return this.maxConcurrent > 0 ? this.maxConcurrent : Math.max(1, moonriseWorkers);
    }

    /**
     * Builds the compute consumer policy for a resolved limit.
     *
     * <p>Absolute concurrency, no per consumer queue bound (the global queue capacity applies),
     * rejection instead of eviction and no queue expiry: a chunk that is dropped because it waited
     * too long leaves a player waiting forever, so waiting is always better than dropping.
     *
     * @param limit absolute number of concurrent rented bodies, at least {@code 1}
     * @return the consumer policy
     * @throws IllegalArgumentException if the limit is not positive
     */
    public ConsumerPolicy consumerPolicy(final int limit) {
        return new ConsumerPolicy(
            ConsumerPolicy.ConcurrencyLimit.absolute(limit),
            -1,
            this.fairShareWeight,
            OverflowPolicy.REJECT,
            Duration.ZERO
        );
    }

    /**
     * Maps a Moonrise priority onto the compute scale.
     *
     * <p>{@code BLOCKING} through {@code HIGH} become {@code CRITICAL}, everything else
     * {@code HIGH}. No generation task is ever mapped to {@code LOW}, because the virtual lane owns
     * {@code LOW} and a chunk body must not run there.
     *
     * @param priority Moonrise priority of the stage
     * @return the compute priority to submit with
     * @throws NullPointerException     if the priority is {@code null}
     * @throws IllegalArgumentException if the priority is {@code COMPLETING}, which cannot schedule
     *                                  work
     */
    public ComputePriority computePriority(final Priority priority) {
        Objects.requireNonNull(priority, "priority");
        return switch (priority) {
            case BLOCKING, HIGHEST, HIGHER, HIGH -> ComputePriority.CRITICAL;
            case NORMAL, LOW, LOWER, LOWEST, IDLE -> ComputePriority.HIGH;
            case COMPLETING -> throw new IllegalArgumentException("COMPLETING is not a schedulable priority");
        };
    }
}
