package kz.bejiihiu.tuff.async.paths;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicReference;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeConsumer;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeRequest;
import kz.bejiihiu.tuff.compute.ComputeTaskHandle;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.OverflowPolicy;
import kz.bejiihiu.tuff.compute.bootstrap.ComputeBootstrap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * The bridge between the search that runs on a region and the search that runs on the compute pool.
 *
 * <p>Vanilla builds a region view over live chunks and searches it inside the mob's tick. This class
 * keeps the sections a search may read as copies ({@link SectionSnapshotCache}), captures the mob
 * values an evaluator asks for ({@link SnapshotPathfindingProfile}), hands the unchanged A* to a
 * compute worker, and installs the result on the region at the start of the mob's next AI step.
 * Following the path, collisions while moving, stuck detection and timeouts never leave the thread
 * that owns the mob.
 *
 * <p>Nothing here is configured and nothing can be switched off. A request that cannot be moved -
 * no engine, another region's chunks in the cube, an evaluator that cannot be rebuilt, a snapshot
 * over budget, a refused submission, a result that no longer describes the navigation - is searched
 * on the region exactly as vanilla does, and the reason is counted. That is the failure path of an
 * offload, not a mode.
 */
public final class PathfindingSync {

    /**
     * Consumer id this path submits under.
     *
     * <p>Stable because it appears in {@code /tuff compute consumers} and in the consumer policy file
     * keyed by id.
     */
    public static final String CONSUMER_ID = "pathfinding";

    /**
     * How old a finished search may be before it is dropped, in ticks.
     *
     * <p>A path computed from a world a few ticks old is still safe to follow: vanilla itself keeps
     * walking stale paths and recomputes them when a block changes. What is not safe is a path that
     * describes a mob position the mob left long ago, so the result has an age budget.
     */
    public static final int MAX_RESULT_AGE_TICKS = 20;

    /**
     * Largest search cube radius that is worth snapshotting, in blocks.
     *
     * <p>A tame walks sixteen blocks; a bee asking for a forty-eight block path would need cubes of
     * sixty-four blocks of copies for a search that costs less than the copies do.
     */
    public static final int MAX_RADIUS = 32;

    private static final Logger LOGGER = LogManager.getLogger("Tuff/Paths");

    /**
     * Policy of the pathfinding consumer.
     *
     * <p>Thirty percent of the pool, as the shipped consumer section already says. The queue is
     * bounded because a stale path is worse than a path that stayed on the region: a full queue costs
     * a refusal, which searches inline, while an unbounded one would hold searches nobody wants any
     * more. Overflow is refused instead of evicting another mob's request.
     */
    private static final ConsumerPolicy POLICY = new ConsumerPolicy(
        ConsumerPolicy.ConcurrencyLimit.relative(0.30d),
        256,
        1.0d,
        OverflowPolicy.REJECT,
        Duration.ZERO
    );

    private static final ComputeConsumer CONSUMER = ComputeConsumer.of(
        CONSUMER_ID,
        Set.of(ComputeTaskType.PATHFINDING),
        ComputePriority.NORMAL,
        POLICY
    );

    private static final PathfindingMetrics METRICS = new PathfindingMetrics();

    private static final Object REGISTRATION = new Object();

    /**
     * Section caches, one per level.
     *
     * <p>Weak keys so an unloaded world takes its copies with it. The map is only touched from region
     * threads and from the command thread.
     */
    private static final Map<Level, SectionSnapshotCache> CACHES = Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Set while the region is re-running a search synchronously, so the nested call cannot offload
     * again and turn one request into a loop.
     */
    private static final ThreadLocal<Boolean> INLINE = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /**
     * The engine a test bound, or {@code null} on a server.
     */
    private static final AtomicReference<Binding> BINDING = new AtomicReference<>();

    /**
     * The world view of a running server: the region thread is the current one, and sections come
     * from the level that owns them.
     */
    private static final WorldView SERVER = new WorldView() {

        @Override
        public boolean owns(final Level level, final BlockPos pos) {
            return level instanceof ServerLevel serverLevel
                && TickThread.isTickThreadFor(serverLevel, pos);
        }

        @Override
        public boolean ownsCube(final Level level, final BlockPos origin, final int radius) {
            return level instanceof ServerLevel serverLevel
                && TickThread.isTickThreadFor(serverLevel, origin, radius);
        }

        @Override
        public SectionSnapshotCache.@Nullable CaptureSource source(final Level level) {
            return level instanceof ServerLevel serverLevel ? new LevelCaptureSource(serverLevel) : null;
        }

        @Override
        public long tick(final Level level) {
            return level.getGameTime();
        }
    };

    private PathfindingSync() {
    }

    /**
     * Returns the counters of this path.
     *
     * @return the metrics
     */
    public static PathfindingMetrics metrics() {
        return METRICS;
    }

    /**
     * Reports the counters as the lines the command prints.
     *
     * @return the report lines, never empty
     */
    public static List<String> reportLines() {
        return METRICS.snapshot().lines();
    }

    /**
     * Drops the snapshot of the section that contains a position that just changed.
     *
     * <p>Called from the block update of the owning region, next to the invalidation of the region
     * path type cache. It has to be cheap: it runs on every block update of the level, so it does
     * nothing at all while no snapshot was ever taken for the level.
     *
     * @param level level the block belongs to
     * @param pos   position that changed
     */
    public static void invalidate(final Level level, final BlockPos pos) {
        final @Nullable SectionSnapshotCache cache = CACHES.get(level);
        if (cache != null) {
            cache.invalidate(pos);
        }
    }

    /**
     * Takes a request off the region if it is safe to.
     *
     * <p>Returns {@code true} when the navigation must not search synchronously: either a search was
     * submitted, or one for the same target is already in flight. Returns {@code false} for every
     * refusal, and the navigation then runs vanilla's search on this thread.
     *
     * @param request request captured by the navigation
     * @return {@code true} when the path will arrive later
     */
    public static boolean offload(final PathRequest request) {
        if (INLINE.get()) {
            METRICS.inline(PathfindingMetrics.Reason.INLINE);
            return false;
        }
        final @Nullable PathPending inFlight = request.navigation().tuffPending();
        if (inFlight != null && inFlight.answers(request.targets(), request.reachRange())) {
            // a goal asking again for the target it already asked for: the answer is on its way
            METRICS.dedup();
            return true;
        }

        final WorldView world = view();
        if (!world.owns(request.level(), request.mob().blockPosition())) {
            METRICS.inline(PathfindingMetrics.Reason.NOT_OWNED);
            return false;
        }
        if (!world.ownsCube(request.level(), request.origin(), request.radius())) {
            METRICS.inline(PathfindingMetrics.Reason.CROSS_REGION);
            return false;
        }
        if (request.radius() > MAX_RADIUS) {
            METRICS.inline(PathfindingMetrics.Reason.OVERSIZE);
            return false;
        }
        final @Nullable NodeEvaluator evaluator = request.navigation().getNodeEvaluator().tuffWorkerCopy();
        if (evaluator == null) {
            // a plugin evaluator keeps the state of one search in fields we cannot rebuild
            METRICS.inline(PathfindingMetrics.Reason.CUSTOM_EVALUATOR);
            return false;
        }
        final @Nullable AsyncComputeScheduler scheduler = scheduler();
        if (scheduler == null || !scheduler.isRunning() || !registered(scheduler)) {
            METRICS.inline(PathfindingMetrics.Reason.NO_ENGINE);
            return false;
        }
        final SectionSnapshotCache.@Nullable CaptureSource source = world.source(request.level());
        if (source == null) {
            METRICS.inline(PathfindingMetrics.Reason.NO_ENGINE);
            return false;
        }

        if (inFlight != null) {
            // the caller wants something else now, so the search in flight is not the answer
            inFlight.cancel();
            METRICS.supersede();
        }

        final long captureStarted = System.nanoTime();
        final int radius = request.radius();
        final SectionSnapshotCache.@Nullable Snapshot snapshot = cache(request.level()).capture(
            source,
            (request.origin().getX() - radius) >> 4,
            (request.origin().getZ() - radius) >> 4,
            (request.origin().getX() + radius) >> 4,
            (request.origin().getZ() + radius) >> 4,
            world.tick(request.level())
        );
        if (snapshot == null) {
            METRICS.inline(PathfindingMetrics.Reason.SNAPSHOT_BUDGET);
            return false;
        }
        final SnapshotPathfindingProfile profile = SnapshotPathfindingProfile.capture(
            request.mob(), SnapshotPathfindingProfile.seed(request.mob(), request.tick()));
        METRICS.captured(System.nanoTime() - captureStarted, snapshot.sectionsCopied(), snapshot.sectionsReused(), snapshot.bytes());

        final PathSearchTask task = new PathSearchTask(
            new SnapshotRegion(snapshot),
            profile,
            evaluator,
            request.targets(),
            request.maxPathLength(),
            request.reachRange(),
            request.maxVisitedNodesMultiplier(),
            request.navigation().pathFinder.maxVisitedNodes(),
            request.captureDebug()
        );
        final PathPending pending = new PathPending(
            request.mob(), request.level(), request.targets(), request.reachRange(), radius, request.tick(), task);
        request.navigation().tuffPending(pending);
        METRICS.submit();

        final ComputeTaskHandle<PathSearchResult> handle;
        try {
            handle = scheduler.enqueue(new ComputeRequest<>(CONSUMER_ID, ComputeTaskType.PATHFINDING, ComputePriority.NORMAL, task));
        } catch (RuntimeException _) {
            // refused: queue full, consumer limit, shutting down. Nothing reached the pool, so this
            // call becomes the synchronous search it would have been
            request.navigation().tuffPending(null);
            METRICS.inline(PathfindingMetrics.Reason.REFUSED);
            return false;
        }
        pending.handle(handle);
        pending.track(handle.future().whenComplete((result, thrown) -> {
            if (thrown != null) {
                pending.fail(thrown);
            } else if (result != null) {
                pending.publish(result);
            }
        }));
        return true;
    }

    /**
     * Returns whether a search of this navigation is still on its way.
     *
     * <p>The navigation asks before it treats "no path yet" as a failure.
     *
     * @param navigation navigation to ask about
     * @return {@code true} when a search was submitted and has not been handled yet
     */
    public static boolean isAwaiting(final PathNavigation navigation) {
        return navigation.tuffPending() != null;
    }

    /**
     * Drops a search that is still in flight.
     *
     * <p>Used when the navigation stops, is told to follow a path it was handed, or is asked to
     * recompute: in all three cases the search in flight describes a call nobody makes any more.
     *
     * @param navigation navigation whose pending search is dropped
     */
    public static void cancel(final PathNavigation navigation) {
        final @Nullable PathPending pending = navigation.tuffPending();
        if (pending == null) {
            return;
        }
        navigation.tuffPending(null);
        pending.cancel();
        METRICS.supersede();
    }

    /**
     * Installs a finished search, or throws it away and re-searches on the region.
     *
     * <p>Called at the start of the mob's AI step, on the region thread, before the goals make their
     * decisions. Everything is validated here, in one place: the mob still exists and is in the level
     * the search was captured from, the result is young enough, the world border still contains the
     * target, and the node the path starts from can still be stood on. Anything else is dropped; a
     * dropped result that leaves the mob without a path is immediately replaced by the synchronous
     * search, so the mob never waits longer than vanilla would make it wait.
     *
     * @param navigation navigation that asked for the path
     */
    public static void apply(final PathNavigation navigation) {
        final @Nullable PathPending pending = navigation.tuffPending();
        if (pending == null) {
            return;
        }
        final long applyStarted = System.nanoTime();
        final int tick = navigation.tuffTick();
        if (pending.age(tick) > MAX_RESULT_AGE_TICKS) {
            drop(navigation, pending, PathfindingMetrics.Reason.STALE);
            return;
        }
        final @Nullable Throwable failure = pending.failure();
        if (failure != null) {
            METRICS.failed();
            LOGGER.warn("Tuff paths: a search failed; the mob searches on the region next tick", failure);
            drop(navigation, pending, PathfindingMetrics.Reason.STALE);
            return;
        }
        final @Nullable PathSearchResult result = pending.result();
        if (result == null) {
            // still searching: the mob keeps whatever path it had
            return;
        }
        METRICS.searched(result.nanos());
        navigation.tuffPending(null);

        final Mob mob = pending.mob();
        final @Nullable Path path = result.path();
        if (path == null) {
            // a definitive "no path": that is the answer, and vanilla would have had it too
            METRICS.apply(System.nanoTime() - applyStarted);
            navigation.tuffInstallPath(null, null, pending.reachRange());
            return;
        }
        if (mob.isRemoved() || mob.level() != pending.level()) {
            METRICS.staleDrop();
            navigation.tuffInstallPath(null, null, pending.reachRange());
            return;
        }
        if (!pending.level().getWorldBorder().isWithinBounds(path.getTarget())) {
            drop(navigation, pending, PathfindingMetrics.Reason.STALE);
            return;
        }
        if (!startStillStands(navigation, mob, path)) {
            drop(navigation, pending, PathfindingMetrics.Reason.STALE);
            return;
        }

        navigation.tuffInstallPath(path, path.getTarget(), pending.reachRange());
        if (navigation.getPath() == null || navigation.getPath().getNodeCount() <= 0) {
            // trimming against the live world removed every node: vanilla would fail the same move
            navigation.tuffInstallPath(null, null, pending.reachRange());
            METRICS.staleDrop();
            METRICS.inline(PathfindingMetrics.Reason.STALE);
            return;
        }
        METRICS.apply(System.nanoTime() - applyStarted);
    }

    /**
     * Checks whether the node a path starts from can still be stood on.
     *
     * <p>This is the only part of a snapshot result that is validated against the live world: a block
     * placed under the mob, or one grown where it stood, invalidates the first step even when the rest
     * of the path is still fine. The check is two block reads and one path type, so it costs less than
     * a recompute and catches the case that would otherwise walk the mob into a wall.
     *
     * @param navigation navigation the path is for
     * @param mob        mob the path is for
     * @param path       finished path
     * @return {@code true} when the path may be followed from where the mob is
     */
    private static boolean startStillStands(
        final PathNavigation navigation,
        final Mob mob,
        final Path path
    ) {
        final Node first = path.getNode(0);
        final BlockPos start = new BlockPos(first.x, first.y, first.z);
        if (start.distToCenterSqr(mob.getX(), mob.getY(), mob.getZ()) > 9.0d) {
            // the mob walked away from where the search started; a path from there is not a path from here
            return false;
        }
        if (!navigation.isStableDestination(start)) {
            return false;
        }
        final PathType type = WalkNodeEvaluator.getPathTypeStatic(mob, start);
        return mob.getPathfindingMalus(type) >= 0.0f;
    }

    /**
     * Throws a finished search away and re-runs it on the region.
     *
     * @param navigation navigation whose result is dropped
     * @param pending    the search being dropped
     * @param reason     why it cannot be used
     */
    private static void drop(
        final PathNavigation navigation,
        final PathPending pending,
        final PathfindingMetrics.Reason reason
    ) {
        navigation.tuffPending(null);
        METRICS.staleDrop();
        METRICS.inline(reason);
        INLINE.set(Boolean.TRUE);
        try {
            // the synchronous search, exactly as vanilla: same view of the world, same evaluator
            final @Nullable Path fresh = navigation.createPath(pending.targets(), pending.reachRange());
            navigation.tuffInstallPath(fresh, null, pending.reachRange());
        } finally {
            INLINE.set(Boolean.FALSE);
        }
    }

    /**
     * Returns the section cache of a level, creating it on first use.
     *
     * @param level level the cache belongs to
     * @return the cache of that level
     */
    static SectionSnapshotCache cache(final Level level) {
        synchronized (CACHES) {
            return CACHES.computeIfAbsent(level, ignored -> new SectionSnapshotCache());
        }
    }

    /**
     * Binds a private engine and world view.
     *
     * <p>Only for tests: a running server reads {@link ComputeBootstrap} and the region thread
     * instead, so nothing in production has to call this. A bound pair wins over the server path for
     * as long as it is bound, and {@link #unbind()} restores it.
     *
     * @param scheduler engine the searches are submitted to
     * @param world     world view the requests are captured with
     * @throws NullPointerException if an argument is {@code null}
     */
    public static void bind(final AsyncComputeScheduler scheduler, final WorldView world) {
        BINDING.set(new Binding(Objects.requireNonNull(scheduler, "scheduler"), Objects.requireNonNull(world, "world")));
    }

    /**
     * Removes a binding installed by {@link #bind}.
     */
    public static void unbind() {
        BINDING.set(null);
    }

    /**
     * Returns the world view requests are captured with.
     *
     * @return the bound view, or the server one
     */
    static WorldView view() {
        final @Nullable Binding bound = BINDING.get();
        return bound == null ? SERVER : bound.world();
    }

    /**
     * Returns the engine the searches go to.
     *
     * @return the bound engine, the running one, or {@code null} when there is none
     */
    static @Nullable AsyncComputeScheduler scheduler() {
        final @Nullable Binding bound = BINDING.get();
        if (bound != null) {
            return bound.scheduler();
        }
        return ComputeBootstrap.status().engine().orElse(null);
    }

    /**
     * Makes sure the consumer is registered on the engine that is about to receive work.
     *
     * <p>Engine registration is idempotent by id, so the only cost on the hot path is the lookup. A
     * restarted engine simply gets the consumer back.
     *
     * @param scheduler engine the search is submitted to
     * @return {@code true} when the consumer is registered and the search may be submitted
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
                final @Nullable ConsumerPolicy configured =
                    scheduler.settings().consumers().overrides().get(CONSUMER_ID);
                scheduler.registerConsumer(configured == null ? CONSUMER : CONSUMER.withPolicy(configured));
                LOGGER.info("Tuff paths: registered consumer {} for the path search", CONSUMER_ID);
                return true;
            } catch (final RuntimeException failure) {
                LOGGER.warn("Tuff paths: could not register consumer {}; searches stay on the region",
                    CONSUMER_ID, failure);
                return false;
            }
        }
    }

    /**
     * What a search needs to know about the world it is leaving, and what a test replaces when there
     * is no server.
     *
     * <p>Two questions are separate on purpose: whether this thread owns the mob, and whether it owns
     * the whole cube the search may read. The first failing is a programming error somewhere else; the
     * second is the ordinary case of a mob standing near a region border, and it is the only one of the
     * two an operator should see as "cross region" in the report.
     */
    public interface WorldView {

        /**
         * Returns whether the calling thread owns the chunk of a position.
         *
         * @param level level the position is in
         * @param pos   position to check
         * @return {@code true} when the caller is the owning region thread
         */
        boolean owns(Level level, BlockPos pos);

        /**
         * Returns whether the calling thread owns every chunk of a cube.
         *
         * @param level  level the cube is in
         * @param origin centre of the cube
         * @param radius half size of the cube
         * @return {@code true} when the caller owns the whole cube
         */
        boolean ownsCube(Level level, BlockPos origin, int radius);

        /**
         * Returns the section source of a level.
         *
         * @param level level to read
         * @return the source, or {@code null} when the level cannot be captured
         */
        SectionSnapshotCache.@Nullable CaptureSource source(Level level);

        /**
         * Returns the tick the snapshot lifetime is counted in.
         *
         * @param level level to read
         * @return a monotonically growing tick of that level
         */
        long tick(Level level);
    }

    /**
     * The engine and world view a test bound together.
     *
     * @param scheduler engine receiving searches
     * @param world     world view the requests are captured with
     */
    private record Binding(AsyncComputeScheduler scheduler, WorldView world) {
    }
}
