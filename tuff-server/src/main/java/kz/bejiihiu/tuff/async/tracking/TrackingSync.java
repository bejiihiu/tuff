package kz.bejiihiu.tuff.async.tracking;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeConsumer;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.OverflowPolicy;
import kz.bejiihiu.tuff.compute.bootstrap.ComputeBootstrap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * The bridge between the region's tracker and the compute pool: one consumer, one task type, and the
 * lookup of the engine.
 *
 * <p>The consumer is always registered when there is an engine, and there is nothing to configure
 * about the path itself. A capture that the queue refuses, or a tick that finds no engine, runs
 * vanilla's block on the region: that is the failure path of an offload, not a mode.
 *
 * <p>Granularity is one tracked entity per task. A region's tracker tick already visits its entities
 * one by one in insertion order, and the plan of an entity is a few microseconds; batching by chunk
 * would need the tracker loop to reach into the chunk map, which would mean a second ordering to keep
 * in sync. The bound that matters is the queue: it is small, it refuses rather than grows, and a
 * refusal costs one inline tick instead of a plan nobody can use any more.
 */
public final class TrackingSync {

    /**
     * Consumer id this path submits under.
     *
     * <p>Stable because it appears in {@code /tuff compute consumers} and in the consumer policy file
     * keyed by id.
     */
    public static final String CONSUMER_ID = "entity-tracking";

    private static final Logger LOGGER = LogManager.getLogger("Tuff/Tracking");

    /**
     * Policy of the tracking consumer.
     *
     * <p>Four tasks at a time, not a share of the pool: a share on eight workers plus the virtual lane
     * rounds to double digits, which is not a limit at all, while a packed region would then be able to
     * fill the pool with tracking work. The queue is small and refuses, because a plan that waited is a
     * plan that arrived after the entity moved again, and half the fair share weight keeps tracking from
     * crowding out the consumers that are waiting on real work.
     */
    private static final ConsumerPolicy POLICY = new ConsumerPolicy(
        ConsumerPolicy.ConcurrencyLimit.absolute(4),
        512,
        0.5d,
        OverflowPolicy.REJECT,
        Duration.ofSeconds(1L)
    );

    private static final ComputeConsumer CONSUMER = ComputeConsumer.of(
        CONSUMER_ID,
        Set.of(ComputeTaskType.CUSTOM),
        ComputePriority.NORMAL,
        POLICY
    );

    private static final Object REGISTRATION = new Object();

    /**
     * Last engine seen, so the per entity lookup does not go through the bootstrap status every tick.
     */
    private static volatile @Nullable AsyncComputeScheduler cached;

    private static final TrackingPool POOL = TrackingSync::submit;

    private TrackingSync() {
    }

    /**
     * Returns the pool a tracker tick hands captures to.
     *
     * @return the pool, never {@code null}
     */
    public static TrackingPool pool() {
        return POOL;
    }

    /**
     * Returns a pool that submits to a specific engine.
     *
     * <p>Only a gate needs this: a running server has one engine and {@link #pool()} finds it. Handing
     * the engine in instead of keeping a static binding keeps a gate from changing what production sees.
     *
     * @param scheduler engine captures are submitted to
     * @return a pool over that engine
     */
    static TrackingPool poolFor(final AsyncComputeScheduler scheduler) {
        return input -> submit(scheduler, input);
    }

    /**
     * Returns the counters of this path.
     *
     * @return one reading of the counters
     */
    public static TrackingMetrics.Snapshot metrics() {
        return TrackingMetrics.snapshot();
    }

    /**
     * Reports the counters as the lines the command prints.
     *
     * @return the report lines, never empty
     */
    public static List<String> reportLines() {
        return TrackingMetrics.reportLines();
    }

    /**
     * Forgets the cached engine, so the next tick looks the running one up again.
     *
     * <p>Called when the engine stops: a restart of the subsystem, a reload of the scheduler settings,
     * a shutdown. Without it the cache would keep answering with an engine that accepts nothing.
     */
    public static void invalidateEngine() {
        cached = null;
    }

    /**
     * Hands one capture to the pool.
     *
     * @param input capture of one tracked entity
     * @return the future of the plan, or {@code null} when there is no engine to take it
     * @throws RuntimeException when the pool refuses this particular work
     */
    static @Nullable CompletableFuture<TrackingUpdate> submit(final TrackingInput input) {
        final @Nullable AsyncComputeScheduler scheduler = scheduler();
        return scheduler == null ? null : submit(scheduler, input);
    }

    /**
     * Hands one capture to a specific engine.
     *
     * @param scheduler engine that receives the plan
     * @param input     capture of one tracked entity
     * @return the future of the plan, or {@code null} when the engine cannot take it
     * @throws RuntimeException when the pool refuses this particular work
     */
    static @Nullable CompletableFuture<TrackingUpdate> submit(final AsyncComputeScheduler scheduler, final TrackingInput input) {
        if (!scheduler.isRunning() || !registered(scheduler)) {
            return null;
        }
        return scheduler.submit(CONSUMER_ID, ComputeTaskType.CUSTOM, ComputePriority.NORMAL, new TrackingPlanTask(input));
    }

    /**
     * Returns the engine captures go to.
     *
     * @return the running engine, or {@code null} when there is none
     */
    static @Nullable AsyncComputeScheduler scheduler() {
        final @Nullable AsyncComputeScheduler known = cached;
        if (known != null && known.isRunning()) {
            return known;
        }
        final @Nullable AsyncComputeScheduler found = ComputeBootstrap.status().engine().orElse(null);
        if (found == null || !found.isRunning()) {
            cached = null;
            return null;
        }
        cached = found;
        return found;
    }

    /**
     * Makes sure the consumer is registered on the engine that is about to receive work.
     *
     * <p>Registration is idempotent by id, so the steady state cost is one lookup. A restarted engine
     * simply gets the consumer back.
     *
     * @param scheduler engine the capture is submitted to
     * @return {@code true} when the consumer is registered and the capture may be submitted
     */
    static boolean registered(final AsyncComputeScheduler scheduler) {
        if (scheduler.consumer(CONSUMER_ID).isPresent()) {
            return true;
        }
        synchronized (REGISTRATION) {
            if (scheduler.consumer(CONSUMER_ID).isPresent()) {
                return true;
            }
            try {
                // a configured limit for this id wins over the built-in one
                final @Nullable ConsumerPolicy configured = scheduler.settings().consumers().overrides().get(CONSUMER_ID);
                scheduler.registerConsumer(configured == null ? CONSUMER : CONSUMER.withPolicy(configured));
                LOGGER.info("Tuff tracking: registered consumer {} for the entity tracker", CONSUMER_ID);
                return true;
            } catch (final RuntimeException failure) {
                LOGGER.warn("Tuff tracking: could not register consumer {}; the tracker stays on the region",
                    CONSUMER_ID, failure);
                return false;
            }
        }
    }
}
