package kz.bejiihiu.tuff.async.paths;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.internal.engine.impl.ComputeSchedulers;
import kz.bejiihiu.tuff.compute.internal.util.ComputeClock;
import kz.bejiihiu.tuff.parity.Seeded;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.AllFeatures;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Gate of the wiring: what the navigation does with a search that left the region.
 *
 * <p>The mob, the level and the region thread are doubles, because a region thread does not exist in
 * a test. Everything between them is the real code: the admission gates, the snapshot, the engine
 * submission, the worker search, the validation and the install. The world is a real grid of
 * sections, so a search over the snapshot is a real search.
 *
 * <p>Counters are compared as deltas, because the metrics are one set for the whole server.
 */
@AllFeatures
@DisplayName("pathfinding wiring")
class PathfindingWiringTest {

    private static final Duration WAIT = Duration.ofSeconds(30L);
    private static PalettedContainerFactory factory;
    private AsyncComputeScheduler engine;
    private SnapshotGrid grid;
    private Level level;
    private Mob mob;
    private TestNavigation navigation;
    private long tick;

    @BeforeAll
    static void registries() {
        factory = PalettedContainerFactory.create(RegistryHelper.registryAccess());
    }

    @BeforeEach
    void world() {
        this.grid = new SnapshotGrid(factory, -64, 384);
        for (int chunkX = 0; chunkX <= 4; chunkX++) {
            for (int chunkZ = 0; chunkZ <= 4; chunkZ++) {
                this.grid.load(chunkX, chunkZ);
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        this.grid.set(chunkX * 16 + x, -61, chunkZ * 16 + z, Blocks.STONE.defaultBlockState());
                    }
                }
            }
        }
        final GridRegion region = new GridRegion(this.grid);
        this.level = mock(Level.class);
        when(this.level.getMinY()).thenReturn(-64);
        when(this.level.getHeight()).thenReturn(384);
        when(this.level.getBlockState(any(BlockPos.class))).thenAnswer(call -> region.getBlockState(call.getArgument(0)));
        when(this.level.getBlockStateIfLoaded(any(BlockPos.class))).thenAnswer(call -> region.getBlockStateIfLoaded(call.getArgument(0)));
        when(this.level.getFluidState(any(BlockPos.class))).thenAnswer(call -> region.getFluidState(call.getArgument(0)));
        when(this.level.getFluidIfLoaded(any(BlockPos.class))).thenAnswer(call -> region.getFluidIfLoaded(call.getArgument(0)));
        when(this.level.getWorldBorder()).thenReturn(this.border());
        when(this.level.getGameTime()).thenAnswer(call -> this.tick);
        when(this.level.registryAccess()).thenReturn(RegistryHelper.registryAccess());
        // an inline search builds a region view over the chunk source; nothing is loaded there, so it
        // reads air everywhere and finds no path, which is all a fallback gate needs to observe
        final net.minecraft.world.level.chunk.ChunkSource chunkSource = mock(net.minecraft.world.level.chunk.ChunkSource.class);
        when(this.level.getChunkSource()).thenReturn(chunkSource);

        this.mob = mock(Mob.class);
        when(this.mob.level()).thenReturn(this.level);
        when(this.mob.getUUID()).thenReturn(new UUID(7L, 11L));
        when(this.mob.getX()).thenReturn(40.5d);
        when(this.mob.getY()).thenReturn(-60.0d);
        when(this.mob.getZ()).thenReturn(40.5d);
        when(this.mob.blockPosition()).thenReturn(new BlockPos(40, -60, 40));
        when(this.mob.getBbWidth()).thenReturn(0.6f);
        when(this.mob.getBbHeight()).thenReturn(1.8f);
        when(this.mob.getBoundingBox()).thenReturn(AABB.ofSize(new Vec3(40.5d, -60.0d, 40.5d), 0.6d, 1.8d, 0.6d));
        when(this.mob.onGround()).thenReturn(true);
        when(this.mob.maxUpStep()).thenReturn(0.6f);
        when(this.mob.getMaxFallDistance()).thenReturn(3);
        when(this.mob.canStandOnFluid(any())).thenReturn(false);
        when(this.mob.getMainHandItem()).thenReturn(ItemStack.EMPTY);
        when(this.mob.getRandom()).thenReturn(RandomSource.create(1L));
        when(this.mob.getPathfindingMalus(any())).thenAnswer(call -> ((PathType) call.getArgument(0)).getMalus());
        when(this.mob.getAttributeBaseValue(any())).thenReturn(16.0d);
        when(this.mob.getAttributeValue(any())).thenReturn(16.0d);
        when(this.mob.isRemoved()).thenReturn(false);

        this.tick = 100L;
        this.navigation = new TestNavigation(this.mob, this.level);
        this.engine = engine();
        PathfindingSync.bind(this.engine, new FixtureView());
    }

    @AfterEach
    void cleanup() {
        PathfindingSync.unbind();
        this.engine.shutdown(Duration.ofSeconds(5L));
    }

    @Test
    @DisplayName("a finished search is installed on the next AI step")
    void aFinishedSearchIsInstalled() throws InterruptedException {
        final long appliedBefore = PathfindingSync.metrics().snapshot().applied();

        assertTrue(this.navigation.moveTo(36.5d, -60.0d, 44.5d, 1.0d), "the move is accepted while the search runs");
        final @Nullable PathPending pending = this.navigation.tuffPending();
        assertNotNull(pending, "the search must be in flight");
        assertNull(this.navigation.getPath(), "no path yet");
        assertTrue(pending.awaitDone(WAIT), "the search must finish");

        this.navigation.tuffApplyOffloadedPath();

        assertNotNull(this.navigation.getPath(), "the result must be installed");
        assertTrue(this.navigation.getPath().getNodeCount() > 0, "the path has nodes");
        assertEquals(new BlockPos(36, -60, 44), this.navigation.getPath().getTarget());
        assertNull(this.navigation.tuffPending(), "the request is finished");
        assertTrue(PathfindingSync.metrics().snapshot().applied() > appliedBefore, "the apply is counted");
    }

    @Test
    @DisplayName("two moves to the same target in one tick queue one search")
    void twoMovesToOneTargetQueueOneSearch() {
        final PathfindingMetrics.Snapshot before = PathfindingSync.metrics().snapshot();

        assertTrue(this.navigation.moveTo(36.5d, -60.0d, 44.5d, 1.0d), "the first move is accepted");
        assertTrue(this.navigation.moveTo(36.5d, -60.0d, 44.5d, 2.0d), "the second move is accepted too");
        assertNotNull(this.navigation.tuffPending(), "one search is in flight");

        final PathfindingMetrics.Snapshot after = PathfindingSync.metrics().snapshot();
        assertEquals(1L, after.submitted() - before.submitted(), "one submission for two moves");
        assertEquals(1L, after.deduped() - before.deduped(), "the second move is served by the first search");
    }

    @Test
    @DisplayName("a mob that is removed before the result lands gets nothing")
    void aRemovedMobDropsTheResult() throws InterruptedException {
        final PathfindingMetrics.Snapshot before = PathfindingSync.metrics().snapshot();
        assertTrue(this.navigation.moveTo(36.5d, -60.0d, 44.5d, 1.0d));
        final @Nullable PathPending pending = this.navigation.tuffPending();
        assertNotNull(pending);
        assertTrue(pending.awaitDone(WAIT), "the search must finish");

        when(this.mob.isRemoved()).thenReturn(true);
        this.navigation.tuffApplyOffloadedPath();

        assertNull(this.navigation.getPath(), "a removed mob keeps no path");
        assertNull(this.navigation.tuffPending(), "the request is gone");
        assertEquals(1L, PathfindingSync.metrics().snapshot().staleDrops() - before.staleDrops(),
            "the result is counted as dropped");
        assertEquals(0L, PathfindingSync.metrics().snapshot().applied() - before.applied(), "nothing was applied");
    }

    @Test
    @DisplayName("a result older than the age budget is thrown away and searched on the region")
    void anAgedResultIsDropped() throws InterruptedException {
        final PathfindingMetrics.Snapshot before = PathfindingSync.metrics().snapshot();
        assertTrue(this.navigation.moveTo(36.5d, -60.0d, 44.5d, 1.0d));
        final @Nullable PathPending pending = this.navigation.tuffPending();
        assertNotNull(pending);
        assertTrue(pending.awaitDone(WAIT), "the search must finish");

        // the mob's AI step ticks on; the search is no longer describing the mob
        for (int step = 0; step <= PathfindingSync.MAX_RESULT_AGE_TICKS; step++) {
            this.navigation.tick();
        }
        this.navigation.tuffApplyOffloadedPath();

        final PathfindingMetrics.Snapshot after = PathfindingSync.metrics().snapshot();
        assertEquals(1L, after.staleDrops() - before.staleDrops(), "the aged result is dropped");
        assertEquals(1L, after.inline().get(PathfindingMetrics.Reason.STALE) - before.inline().get(PathfindingMetrics.Reason.STALE),
            "the region searched instead");
        assertEquals(1, this.navigation.inlineSearches, "the region really took the search back");
        assertEquals(0L, after.searches() - before.searches(), "the aged result was never even read");
        assertEquals(0L, after.applied() - before.applied(), "nothing was applied");
    }

    @Test
    @DisplayName("a cube that crosses a region border stays on the region")
    void aCrossRegionCubeStaysInline() {
        final PathfindingMetrics.Snapshot before = PathfindingSync.metrics().snapshot();
        PathfindingSync.bind(this.engine, new FixtureView() {
            @Override
            public boolean ownsCube(final Level checked, final BlockPos origin, final int radius) {
                return false;
            }
        });

        assertFalse(this.offload(36.5d, 44.5d), "the search is refused, so it stays on the region");
        assertNull(this.navigation.tuffPending(), "nothing is in flight");

        final PathfindingMetrics.Snapshot after = PathfindingSync.metrics().snapshot();
        assertEquals(1L, after.inline().get(PathfindingMetrics.Reason.CROSS_REGION)
            - before.inline().get(PathfindingMetrics.Reason.CROSS_REGION), "counted as a cross region refusal");
        assertEquals(0L, after.submitted() - before.submitted(), "nothing was submitted");
    }

    @Test
    @DisplayName("an evaluator that cannot be rebuilt stays on the region")
    void aCustomEvaluatorStaysInline() {
        final PathfindingMetrics.Snapshot before = PathfindingSync.metrics().snapshot();
        this.navigation = new TestNavigation(this.mob, this.level) {
            @Override
            protected PathFinder createPathFinder(final int maxVisitedNodes) {
                // a plugin evaluator: a subclass of the built-in one, with state we cannot rebuild
                this.nodeEvaluator = new WalkNodeEvaluator() {
                };
                return new PathFinder(this.nodeEvaluator, maxVisitedNodes);
            }
        };

        assertFalse(this.offload(36.5d, 44.5d), "an evaluator that cannot be rebuilt stays on the region");

        final PathfindingMetrics.Snapshot after = PathfindingSync.metrics().snapshot();
        assertEquals(1L, after.inline().get(PathfindingMetrics.Reason.CUSTOM_EVALUATOR)
            - before.inline().get(PathfindingMetrics.Reason.CUSTOM_EVALUATOR), "counted as a custom evaluator refusal");
        assertNull(this.navigation.tuffPending(), "nothing is in flight");
    }

    @Test
    @DisplayName("without a running engine every move is a synchronous search")
    void withoutAnEngineEverythingIsInline() {
        final PathfindingMetrics.Snapshot before = PathfindingSync.metrics().snapshot();
        // the engine is bound but stopped, which is what a shutdown server looks like
        this.engine.shutdown(Duration.ofSeconds(5L));

        assertFalse(this.offload(36.5d, 44.5d), "without an engine the search stays on the region");

        final PathfindingMetrics.Snapshot after = PathfindingSync.metrics().snapshot();
        assertEquals(1L, after.inline().get(PathfindingMetrics.Reason.NO_ENGINE)
            - before.inline().get(PathfindingMetrics.Reason.NO_ENGINE), "counted as no engine");
        assertNull(this.navigation.tuffPending(), "nothing is in flight");
    }

    @Test
    @DisplayName("the consumer is registered with the pathfinding type and normal priority")
    void theConsumerIsRegistered() {
        assertTrue(this.navigation.moveTo(36.5d, -60.0d, 44.5d, 1.0d));
        assertTrue(this.engine.consumer(PathfindingSync.CONSUMER_ID).isPresent(), "the consumer is registered");
        assertTrue(this.engine.consumer(PathfindingSync.CONSUMER_ID).orElseThrow().allowedTaskTypes()
            .contains(ComputeTaskType.PATHFINDING), "it may submit pathfinding work");
        assertEquals(ComputePriority.NORMAL,
            this.engine.consumer(PathfindingSync.CONSUMER_ID).orElseThrow().maxPriority(),
            "normal priority, so the platform lane takes it");
    }

    @Test
    @DisplayName("a stop drops the search in flight")
    void aStopDropsTheSearch() {
        assertTrue(this.navigation.moveTo(36.5d, -60.0d, 44.5d, 1.0d));
        assertNotNull(this.navigation.tuffPending());

        this.navigation.stop();

        assertNull(this.navigation.tuffPending(), "a stopped navigation waits for nothing");
        assertNull(this.navigation.getPath());
    }

    @Test
    @DisplayName("a stop then a newer target replaces the search in flight")
    void aNewTargetReplacesTheSearch() {
        final PathfindingMetrics.Snapshot before = PathfindingSync.metrics().snapshot();
        assertTrue(this.navigation.moveTo(36.5d, -60.0d, 44.5d, 1.0d));
        final @Nullable PathPending first = this.navigation.tuffPending();
        assertNotNull(first);

        assertTrue(this.navigation.moveTo(44.5d, -60.0d, 36.5d, 1.0d));
        assertNotNull(this.navigation.tuffPending(), "a new search is in flight");
        assertNotSame(first, this.navigation.tuffPending(), "and it is not the first one");

        final PathfindingMetrics.Snapshot after = PathfindingSync.metrics().snapshot();
        assertEquals(2L, after.submitted() - before.submitted(), "both searches were submitted");
        assertEquals(1L, after.superseded() - before.superseded(), "the first one was superseded");
    }

    @Test
    @DisplayName("the path the pipeline installs is the vanilla path for every deterministic case")
    void theInstalledPathIsTheVanillaPath() throws InterruptedException {
        final Seeded seeded = Seeded.of(20261129L).fork(7L);
        final GridRegion reference = new GridRegion(this.grid);
        int found = 0;
        int compared = 0;
        final StringBuilder failures = new StringBuilder();
        for (int index = 0; index < 200; index++) {
            final Seeded fork = seeded.fork(index);
            final BlockPos target = new BlockPos(30 + fork.nextInt(20), -60, 30 + fork.nextInt(20));
            final @Nullable Path expected = new PathFinder(new WalkNodeEvaluator(), 256).findPath(
                reference,
                this.referenceProfile(fork),
                Set.of(target),
                16.0f,
                1,
                1.0f
            );

            assertTrue(this.navigation.moveTo(target.getX() + 0.5d, -60.0d, target.getZ() + 0.5d, 1.0d),
                "case " + index + ": the move is accepted");
            final @Nullable PathPending pending = this.navigation.tuffPending();
            assertNotNull(pending, "case " + index + ": the search is in flight");
            assertTrue(pending.awaitDone(WAIT), "case " + index + ": the search must finish");
            final @Nullable PathSearchResult searched = pending.result();
            final @Nullable Throwable failure = pending.failure();
            this.navigation.tuffApplyOffloadedPath();
            final @Nullable Path actual = this.navigation.getPath();
            compared++;
            if (expected != null) {
                found++;
            }
            final @Nullable String difference = describe(expected, actual);
            if (difference != null && failures.length() < 2000) {
                failures.append("\n  case ").append(index).append(" target ").append(target).append(": ").append(difference)
                    .append("; search returned ").append(searched == null ? "nothing" : String.valueOf(searched.path()))
                    .append(", failure ").append(failure);
            }
            // the mob does not move in this gate, so the next case starts from the same place
            this.navigation.stop();
            this.navigation.tuffInstallPath(null, null, 1);
        }
        System.out.println("[tuff-paths] pipeline parity: " + compared + " cases, " + found
            + " with a path, " + (failures.length() == 0 ? "0 mismatch(es)" : failures.toString()));
        for (final String line : PathfindingSync.reportLines()) {
            // what an operator sees in /tuff compute consumers, on two hundred real searches
            System.out.println("[tuff-paths] " + line);
        }
        assertTrue(failures.length() == 0, "the installed path must be the synchronous one: " + failures);
        assertTrue(found > 0, "the gate must actually find paths");
    }

    /**
     * Builds the profile the reference search uses: the same values the mob double answers with.
     *
     * @param seeded deterministic random of the case
     * @return the profile
     */
    private FixtureProfile referenceProfile(final Seeded seeded) {
        return new FixtureProfile(
            0.6f,
            1.8f,
            40.5d,
            -60.0d,
            40.5d,
            true,
            0.6f,
            3,
            false,
            new FixtureProfile.WorldConstants(-64, 384, 62, Seeded.mix(1L, seeded.nextInt(1000)))
        );
    }

    /**
     * Compares two paths at the levels the gate demands.
     *
     * @param expected the synchronous path
     * @param actual   the path the pipeline installed
     * @return a description of the first difference, or {@code null} when they agree
     */
    private static @Nullable String describe(final @Nullable Path expected, final @Nullable Path actual) {
        if (expected == null || actual == null) {
            return expected == actual ? null : "one side has a path, the other does not (vanilla null="
                + (expected == null) + ", pipeline null=" + (actual == null) + ")";
        }
        if (!expected.getTarget().equals(actual.getTarget())) {
            return "targets differ: " + expected.getTarget() + " against " + actual.getTarget();
        }
        if (expected.canReach() != actual.canReach()) {
            return "reached differs";
        }
        if (expected.getNodeCount() != actual.getNodeCount()) {
            return "node counts differ: " + expected.getNodeCount() + " against " + actual.getNodeCount();
        }
        for (int index = 0; index < expected.getNodeCount(); index++) {
            final Node wanted = expected.getNode(index);
            final Node got = actual.getNode(index);
            if (wanted.x != got.x || wanted.y != got.y || wanted.z != got.z) {
                return "node " + index + " differs: " + wanted.x + "," + wanted.y + "," + wanted.z
                    + " against " + got.x + "," + got.y + "," + got.z;
            }
        }
        return null;
    }

    /**
     * Runs the admission decision the way the navigation funnels it, without the vanilla search behind
     * it.
     *
     * <p>A refusal is followed by the synchronous search, and that path really does build a region view
     * over the level, which a double cannot provide. The gate is about the decision, so it is taken
     * directly; the search that follows a refusal is covered by the age case, where the navigation
     * replaces it with a counter.
     *
     * @param x target x, with the half block offset a move uses
     * @param z target z, with the half block offset a move uses
     * @return what the admission decided
     */
    private boolean offload(final double x, final double z) {
        final BlockPos target = BlockPos.containing(x, -60.0d, z);
        final BlockPos origin = this.mob.blockPosition();
        return PathfindingSync.offload(new PathRequest(
            this.navigation,
            this.mob,
            this.level,
            Set.of(target),
            origin,
            24,
            1,
            16.0f,
            1.0f,
            this.navigation.tuffTick(),
            false,
            null
        ));
    }

    /**
     * Builds the border every case starts with: a normal world border far around the action.
     *
     * @return the border of the level
     */
    private WorldBorder border() {
        final WorldBorder border = new WorldBorder();
        border.setCenter(0.0d, 0.0d);
        border.setSize(29_999_984.0d);
        return border;
    }

    /**
     * Builds and starts the engine the gate submits to.
     *
     * @return a started engine
     */
    private static AsyncComputeScheduler engine() {
        final int workers = 2;
        final ComputeSettings defaults = ComputeSettings.defaults();
        final ComputeSettings settings = new ComputeSettings(
            new ComputeSettings.Workers(workers, 1, workers, Duration.ofSeconds(5L), "tuff-paths-test"),
            new ComputeSettings.QueueSettings(4096, defaults.queue().overflowPolicy()),
            defaults.scheduling(),
            new ComputeSettings.Consumers(ConsumerPolicy.defaults(), Map.of(), true),
            defaults.metrics(),
            defaults.adaptive(),
            ComputeSettings.Lanes.defaults(),
            Duration.ofSeconds(1L)
        );
        final AsyncComputeScheduler scheduler = ComputeSchedulers.create(settings, ComputeClock.system(), workers);
        scheduler.start();
        return scheduler;
    }

    /**
     * The world view of the gate: this test thread owns everything, and sections come from the grid.
     */
    private class FixtureView implements PathfindingSync.WorldView {

        @Override
        public boolean owns(final Level checked, final BlockPos pos) {
            return true;
        }

        @Override
        public boolean ownsCube(final Level checked, final BlockPos origin, final int radius) {
            return true;
        }

        @Override
        public SectionSnapshotCache.@Nullable CaptureSource source(final Level checked) {
            return PathfindingWiringTest.this.grid;
        }

        @Override
        public long tick(final Level checked) {
            return PathfindingWiringTest.this.tick;
        }
    }

    /**
     * A navigation with no region of its own: the funnel under test, without the ground specific
     * surface handling, which is region code and is covered by its own behaviour.
     */
    private static class TestNavigation extends PathNavigation {

        /**
         * Synchronous searches this navigation ran instead of offloading.
         */
        int inlineSearches;

        TestNavigation(final Mob mob, final Level level) {
            super(mob, level);
        }

        /**
         * Counts the synchronous search a dropped result falls back to.
         *
         * <p>The real one builds a region view over the level, which needs a server; the gate only has
         * to see that the region took the search back, so the answer is a counter and no path.
         *
         * @param positions  positions the search would try to reach
         * @param reachRange distance at which a target counts as reached
         * @return always {@code null}, as a search that found nothing
         */
        @Override
        public @Nullable Path createPath(final Set<BlockPos> positions, final int reachRange) {
            this.inlineSearches++;
            return null;
        }

        @Override
        protected PathFinder createPathFinder(final int maxVisitedNodes) {
            this.nodeEvaluator = new WalkNodeEvaluator();
            return new PathFinder(this.nodeEvaluator, maxVisitedNodes);
        }

        @Override
        protected boolean canUpdatePath() {
            return true;
        }

        @Override
        protected Vec3 getTempMobPos() {
            return new Vec3(this.mob.getX(), this.mob.getY(), this.mob.getZ());
        }

        @Override
        public boolean canNavigateGround() {
            return true;
        }
    }
}
