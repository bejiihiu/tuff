package kz.bejiihiu.tuff.async.blockentity;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeConsumer;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.OverflowPolicy;
import kz.bejiihiu.tuff.compute.bootstrap.ComputeBootstrap;
import kz.bejiihiu.tuff.threads.relief.ReliefTrigger;
import kz.bejiihiu.tuff.threads.relief.ReliefUnit;
import kz.bejiihiu.tuff.threads.relief.ReliefWindow;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * The hopper cluster hook: one entry point from the hopper body, one relief unit, one consumer.
 *
 * <p>The hook runs on the region thread for every hopper that the park did not already skip. When the
 * region has a cluster that contains the hopper, the cluster decides the tick; otherwise the hopper
 * adds itself to the region's candidate list and runs vanilla. A candidate list costs one set add and
 * one map lookup, so a calm region pays nothing for a feature it is not using.
 *
 * <p>The planner is the region relief unit: the trigger opens a window when a region keeps
 * overrunning, the unit captures the clusters of that region, and their horizons are computed on the
 * {@code block-entities} consumer with {@code NORMAL} priority. A region that is calm never captures a
 * cluster, because computing a horizon on the region would cost more than the vanilla tick it would
 * replace and there would be no relief to spend it on.
 *
 * <p>Nothing is a mode and nothing is a switch. If the pool is not running, the queue refuses the
 * work or a snapshot cannot pass the checks, the cluster simply stays on the vanilla path.
 */
public final class BlockEntityClusters {

    /**
     * Consumer id this path submits under. Stable: it appears in {@code /tuff compute consumers} and
     * in the consumer policy file keyed by id.
     */
    public static final String CONSUMER_ID = "block-entities";

    /**
     * Ticks one plan simulates.
     */
    static final int HORIZON = 20;

    /**
     * Hoppers one cluster may contain.
     */
    static final int MAX_CLUSTER_SIZE = 16;

    /**
     * Containers one cluster may contain, including both halves of a double chest.
     */
    static final int MAX_CLUSTER_CONTAINERS = 64;

    /**
     * Region ownership as the live server answers it. The harness replaces both methods, because a
     * test thread is not a region and the real answer there is "nobody owns anything".
     */
    static Ownership ownership = new Ownership() {

        @Override
        public boolean owns(final Level level, final BlockPos pos) {
            return TickThread.isTickThreadFor(level, pos);
        }

        @Override
        public boolean ownsCube(final Level level, final BlockPos origin, final int radius) {
            return TickThread.isTickThreadFor(level, origin, radius);
        }
    };

    /**
     * Where a plan goes. The server submits to compute; a test substitutes a synchronous submitter so
     * the model runs on the test thread and the gate stays deterministic.
     */
    static PlanSubmitter submitter = BlockEntityClusters::submitToCompute;

    private static final Logger LOGGER = LogManager.getLogger("Tuff/BlockEntities");

    /**
     * A cluster is a relief workload: a fifth of the pool at most, a bounded queue, and a refusal
     * (which is an inline tick) rather than eviction.
     */
    private static final ConsumerPolicy POLICY = new ConsumerPolicy(
        ConsumerPolicy.ConcurrencyLimit.relative(0.20d),
        64,
        0.5d,
        OverflowPolicy.REJECT,
        Duration.ZERO
    );

    private static final ComputeConsumer CONSUMER = ComputeConsumer.of(
        CONSUMER_ID,
        Set.of(ComputeTaskType.CUSTOM),
        ComputePriority.NORMAL,
        POLICY
    );

    private static final Object REGISTRATION = new Object();
    private static final ClusterReliefUnit UNIT = new ClusterReliefUnit();
    private static final ThreadLocal<@Nullable RegionClusters> CURRENT = new ThreadLocal<>();

    private BlockEntityClusters() {
    }

    /**
     * Answers whether a position, and a cube around it, belong to the ticking region.
     */
    interface Ownership {

        /**
         * Answers whether the ticking region owns a position.
         *
         * @param level level the position is in
         * @param pos   position to check
         * @return {@code true} when the current region owns it
         */
        boolean owns(Level level, BlockPos pos);

        /**
         * Answers whether the ticking region owns a cube.
         *
         * @param level  level the cube is in
         * @param origin centre of the cube
         * @param radius block radius
         * @return {@code true} when the current region owns the cube
         */
        boolean ownsCube(Level level, BlockPos origin, int radius);
    }

    /**
     * A compute submission that delivers its result to the region side.
     */
    @FunctionalInterface
    interface PlanSubmitter {

        /**
         * Submits one plan.
         *
         * @param task   body to run
         * @param done   consumer of the plan, called with null when nothing was produced
         */
        void submit(ClusterPlanTask task, Consumer<@Nullable ClusterPlan> done);
    }

    static Ownership ownership() {
        return ownership;
    }

    static int horizon() {
        return HORIZON;
    }

    /**
     * The tick hook. Called from the hopper body after the park decided not to skip it.
     *
     * @param level  level of the hopper
     * @param pos    hopper position
     * @param state  hopper block state
     * @param hopper the hopper
     * @return {@code true} when the caller must skip the vanilla body
     */
    public static boolean tick(
        final Level level,
        final BlockPos pos,
        final BlockState state,
        final HopperBlockEntity hopper
    ) {
        try {
            final RegionizedWorldData data = level.getCurrentWorldData();
            if (data == null) {
                return false;
            }
            RegionClusters regions = (RegionClusters) data.tuff$blockEntityClusters();
            if (regions == null) {
                regions = new RegionClusters(data, level);
                data.tuff$blockEntityClusters(regions);
            }
            if (CURRENT.get() != regions) {
                CURRENT.set(regions);
            }
            final @Nullable ClusterState cluster = regions.stateFor(pos.asLong());
            if (cluster != null) {
                return cluster.tick(level);
            }
            regions.candidate(pos.asLong());
            return false;
        } catch (Throwable _) {
            // a block entity ticker that throws loses the hopper with its contents, so any bug here
            // has to cost one vanilla tick, never the hopper
            ClusterMetrics.failed();
            return false;
        }
    }

    /**
     * Registers the planner on the relief trigger.
     *
     * <p>Called once while the compute engine starts. Registration is by instance, so a second call
     * keeps one entry.
     *
     * @param trigger trigger of the running engine
     */
    public static void registerRelief(final ReliefTrigger trigger) {
        if (trigger.register(UNIT)) {
            LOGGER.info("Tuff block entities: registered the hopper cluster planner as the region relief unit {}", UNIT.id());
        }
    }

    /**
     * Returns the singleton unit, for tests that drive the trigger by hand.
     *
     * @return the unit
     */
    public static ReliefUnit reliefUnit() {
        return UNIT;
    }

    static void windowOpened(final ReliefWindow window) {
        if (Thread.currentThread() != window.owner()) {
            return;
        }
        final @Nullable RegionClusters regions = CURRENT.get();
        if (regions == null) {
            return;
        }
        try {
            regions.openWindow(window.epoch());
        } catch (Throwable _) {
            ClusterMetrics.failed();
        }
    }

    static void windowClosed(final ReliefWindow window) {
        if (Thread.currentThread() != window.owner()) {
            return;
        }
        final @Nullable RegionClusters regions = CURRENT.get();
        if (regions != null) {
            regions.closeWindow(window.epoch());
        }
    }

    static void submit(final ClusterPlanTask task, final Consumer<@Nullable ClusterPlan> done) {
        try {
            submitter.submit(task, done);
        } catch (Throwable _) {
            done.accept(null);
        }
    }

    /**
     * Reports the counters as the lines the command prints.
     *
     * @return the report line, never empty
     */
    public static List<String> reportLines() {
        return ClusterMetrics.reportLines();
    }

    private static void submitToCompute(final ClusterPlanTask task, final Consumer<@Nullable ClusterPlan> done) {
        final @Nullable AsyncComputeScheduler scheduler = ComputeBootstrap.status().engine().orElse(null);
        if (scheduler == null || !scheduler.isRunning() || !registered(scheduler)) {
            ClusterMetrics.refused(ClusterRefusal.NO_ENGINE);
            done.accept(null);
            return;
        }
        try {
            final CompletableFuture<ClusterPlan> future = scheduler.submit(
                CONSUMER_ID,
                ComputeTaskType.CUSTOM,
                ComputePriority.NORMAL,
                task
            );
            future.whenComplete((plan, failure) -> done.accept(failure == null ? plan : null));
        } catch (RuntimeException _) {
            // refused: queue full, consumer limit, shutting down - the plan never left the region
            ClusterMetrics.refused(ClusterRefusal.NO_ENGINE);
            done.accept(null);
        }
    }

    private static boolean registered(final AsyncComputeScheduler scheduler) {
        if (scheduler.consumer(CONSUMER_ID).isPresent()) {
            return true;
        }
        synchronized (REGISTRATION) {
            if (scheduler.consumer(CONSUMER_ID).isPresent()) {
                return true;
            }
            try {
                final @Nullable ConsumerPolicy configured = scheduler.settings().consumers().overrides().get(CONSUMER_ID);
                scheduler.registerConsumer(configured == null ? CONSUMER : CONSUMER.withPolicy(configured));
                LOGGER.info("Tuff block entities: registered consumer {} for the hopper clusters", CONSUMER_ID);
                return true;
            } catch (final RuntimeException failure) {
                LOGGER.warn("Tuff block entities: could not register consumer {}; the clusters stay inline", CONSUMER_ID, failure);
                return false;
            }
        }
    }
}
