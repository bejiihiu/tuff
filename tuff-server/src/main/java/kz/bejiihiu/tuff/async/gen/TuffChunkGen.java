package kz.bejiihiu.tuff.async.gen;

import ca.spottedleaf.concurrentutil.executor.thread.BalancedPrioritisedThreadPool;
import ca.spottedleaf.moonrise.common.util.MoonriseCommon;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.bootstrap.ComputeBootstrap;
import org.jspecify.annotations.Nullable;

/**
 * Process wide owner of the chunk generation rental.
 *
 * <p>One adapter exists per chunk system, and all of them share three things that cannot live in an
 * instance:
 *
 * <ul>
 *     <li>the sub-order generator. Moonrise's ordering key is {@code (priority, [stream], subOrder)}
 *     and the tie break is the task id of one {@code AreaDependentQueue}; two chunk systems whose
 *     sub-orders restarted at zero would interleave their own counters. One {@link AtomicLong} for
 *     the process keeps them monotone;</li>
 *     <li>the "rental is closed" flag. Once the server starts shutting down, new work must go to
 *     Moonrise's queue and never into a compute engine that is about to stop;</li>
 *     <li>the drain. The chunk system stops after the compute engine in the server's own shutdown
 *     order, so the rental has to be closed and drained right before the engine is stopped.</li>
 * </ul>
 *
 * <p>The engine is looked up through {@link ComputeBootstrap} on every resolve instead of being
 * captured once: the bootstrap owns the lifecycle and is the only component that knows whether the
 * engine is still running.
 */
public final class TuffChunkGen {

    /**
     * Consumer id the rental submits under.
     */
    public static final String CONSUMER_ID = ChunkGenPolicy.CONSUMER_ID;

    /**
     * How long the shutdown hook waits for rented bodies by default.
     */
    public static final Duration DEFAULT_DRAIN_TIMEOUT = Duration.ofSeconds(10L);

    private static final System.Logger LOG = System.getLogger(TuffChunkGen.class.getName());

    private static final long DRAIN_POLL_NANOS = 1_000_000L;

    private static final AtomicLong SUB_ORDER = new AtomicLong();

    private static final Set<RentedChunkExecutor> LIVE = ConcurrentHashMap.newKeySet();

    private static volatile boolean rentalClosed;

    private static volatile Supplier<@Nullable AsyncComputeScheduler> engineSource =
        () -> ComputeBootstrap.status().engine().orElse(null);

    private TuffChunkGen() {
    }

    /**
     * Installs the rental for one chunk system.
     *
     * @param fallback  Moonrise's own generation executor, which stays the fallback
     * @param worldName world the chunk system belongs to, used in diagnostics
     * @return the executor the chunk scheduler must store as its generation executor
     * @throws NullPointerException if an argument is {@code null}
     */
    public static ChunkGenExecutor install(
        final BalancedPrioritisedThreadPool.OrderedStreamGroup.Queue fallback,
        final String worldName
    ) {
        final RentedChunkExecutor executor = new RentedChunkExecutor(
            ChunkGenPolicy.defaults(),
            fallback,
            fallback::halt,
            fallback::isActive,
            worldName,
            engineSource,
            TuffChunkGen::moonriseWorkers
        );
        register(executor);
        LOG.log(System.Logger.Level.INFO,
            "chunk generation (" + worldName + "): parallel stage bodies rent from the compute pool as consumer '"
                + CONSUMER_ID + "' (limit " + describeLimit() + ", fair share weight "
                + ChunkGenPolicy.DEFAULT_FAIR_SHARE_WEIGHT + "); area dependent stages stay on Moonrise");
        return executor;
    }

    /**
     * Adds an adapter to the live set.
     *
     * <p>Package private so the drain can be exercised without a real chunk system: the production
     * path is {@link #install} and nothing else.
     *
     * @param executor adapter to track
     */
    static void register(final RentedChunkExecutor executor) {
        LIVE.add(executor);
    }

    /**
     * Forgets one executor that halted.
     *
     * @param executor executor to remove from the live set
     */
    static void forget(final RentedChunkExecutor executor) {
        LIVE.remove(executor);
    }

    /**
     * Returns the next process wide sub-order.
     *
     * @return a monotone sub-order
     */
    static long nextSubOrder() {
        return SUB_ORDER.getAndIncrement();
    }

    /**
     * Checks whether the rental was closed for the shutdown.
     *
     * @return {@code true} after {@link #closeRental()}
     */
    public static boolean rentalClosed() {
        return rentalClosed;
    }

    /**
     * Closes the rental: every new stage task goes to Moonrise's queue from now on.
     *
     * <p>Idempotent. It does not wait - {@link #awaitRentalDrain(Duration)} does - so the shutdown
     * can decide how long a running chunk body may still take.
     *
     * @return {@code true} if this call closed the rental, {@code false} if it was already closed
     */
    public static boolean closeRental() {
        if (rentalClosed) {
            return false;
        }
        rentalClosed = true;
        return true;
    }

    /**
     * Re-opens the rental.
     *
     * <p>Called at server start, before any chunk system exists, and by tests that share a JVM. The
     * shipped shutdown path never re-opens it.
     */
    static void openRental() {
        rentalClosed = false;
    }

    /**
     * Closes the rental and waits until every rented stage is done or handed back.
     *
     * <p>Must run before the compute engine is stopped. It is not needed for correctness - the chunk
     * system halts and saves on its own later - but it removes the window in which the engine stops
     * its workers under a body that is still writing a {@code ProtoChunk}, and it makes the shutdown
     * log say how long the body took.
     *
     * <p>Waiting only for executing bodies is not enough: a task can be accepted by the engine and
     * still sit in its queue when the shutdown starts, and stopping the engine under it would throw
     * the stage away. So the wait covers both the bodies and the accepted submissions, and whatever
     * is still queued when the timeout ends is handed back to Moonrise's own queue before this returns
     * - the chunk system's halt then drains it exactly like a non-rented stage.
     *
     * @param timeout maximum wait for the running and accepted work
     * @return {@code true} if nothing was running and nothing was left on the rental when the wait
     *     ended; a {@code false} means the remaining bodies keep running and Moonrise keeps waiting
     *     for them during the chunk system's own halt
     * @throws NullPointerException if {@code timeout} is {@code null}
     */
    public static boolean awaitRentalDrain(final Duration timeout) {
        closeRental();
        final long startedNanos = System.nanoTime();
        final long deadline = startedNanos + Math.max(0L, timeout.toNanos());
        int running;
        int accepted;
        while (true) {
            running = 0;
            accepted = 0;
            for (final RentedChunkExecutor executor : LIVE) {
                running += executor.inFlight();
                accepted += executor.accepted();
            }
            if (running + accepted == 0 || System.nanoTime() >= deadline) {
                break;
            }
            LockSupport.parkNanos(DRAIN_POLL_NANOS);
        }
        if (accepted > 0) {
            // the engine is about to stop and would cancel these itself, but handing them back here
            // means the stage chain is already on Moonrise before the compute workers go away
            for (final RentedChunkExecutor executor : LIVE) {
                executor.handBackAccepted();
            }
            accepted = 0;
            for (final RentedChunkExecutor executor : LIVE) {
                accepted += executor.accepted();
            }
        }
        final long elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L;
        if (running == 0 && accepted == 0) {
            LOG.log(System.Logger.Level.INFO,
                "chunk generation: rented tasks drained in " + elapsedMillis + "ms (0 still running)");
        } else {
            LOG.log(System.Logger.Level.WARNING,
                "chunk generation: rented tasks did not drain in " + elapsedMillis + "ms (" + running
                    + " running, " + accepted + " queued); the chunk system keeps waiting for them during"
                    + " its own halt");
        }
        return running == 0 && accepted == 0;
    }

    /**
     * Returns the process wide snapshot of the rental.
     *
     * @return summed counters of every live adapter
     */
    public static ChunkGenStats snapshot() {
        ChunkGenStats total = ChunkGenStats.empty();
        for (final RentedChunkExecutor executor : LIVE) {
            total = add(total, executor.snapshot());
        }
        return total;
    }

    /**
     * Replaces where the engine is looked up.
     *
     * <p>Test seam only: the server always uses {@link ComputeBootstrap}. Package private on
     * purpose, so production code has exactly one path to the engine.
     *
     * @param source new engine source
     */
    static void engineSourceForTesting(final Supplier<@Nullable AsyncComputeScheduler> source) {
        engineSource = source;
    }

    /**
     * Describes the configured limit for the startup log.
     *
     * @return the automatic limit with the worker count it resolves to, or the number
     */
    private static String describeLimit() {
        final ChunkGenPolicy policy = ChunkGenPolicy.defaults();
        if (policy.maxConcurrent() != ChunkGenPolicy.AUTOMATIC) {
            return Integer.toString(policy.maxConcurrent());
        }
        return "auto, " + moonriseWorkers() + " Moonrise workers";
    }

    /**
     * Returns how many workers Moonrise's own pool is sized for.
     *
     * <p>Read lazily because the pool size is set after the first chunk scheduler exists. Falls back
     * through the live count and finally a quarter of the process cores, which is the rule Moonrise
     * itself applies when no configuration overrides it.
     *
     * @return a worker count, at least {@code 1}
     */
    private static int moonriseWorkers() {
        final int core = MoonriseCommon.WORKER_POOL.getCoreThreads().length;
        if (core > 0) {
            return core;
        }
        final int alive = MoonriseCommon.WORKER_POOL.getAliveThreads().length;
        if (alive > 0) {
            return alive;
        }
        return Math.max(1, Runtime.getRuntime().availableProcessors() / 4);
    }

    /**
     * Adds two snapshots: counters are summed and the gauges are summed as well, because every
     * adapter has its own consumer and its own active bodies.
     *
     * @param left  first snapshot
     * @param right second snapshot
     * @return the sum
     */
    private static ChunkGenStats add(final ChunkGenStats left, final ChunkGenStats right) {
        return new ChunkGenStats(
            left.worlds() + right.worlds(),
            Math.max(left.limit(), right.limit()),
            left.active() + right.active(),
            left.queued() + right.queued(),
            left.rented() + right.rented(),
            left.fallback() + right.fallback(),
            left.rejected() + right.rejected(),
            left.degraded() + right.degraded(),
            left.priorityMoves() + right.priorityMoves(),
            left.cancelledBeforeStart() + right.cancelledBeforeStart(),
            left.startedAfterCancel() + right.startedAfterCancel()
        );
    }
}
