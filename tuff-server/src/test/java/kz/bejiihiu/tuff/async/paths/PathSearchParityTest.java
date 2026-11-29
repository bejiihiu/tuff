package kz.bejiihiu.tuff.async.paths;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import kz.bejiihiu.tuff.parity.Seeded;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.pathfinder.AmphibiousNodeEvaluator;
import net.minecraft.world.level.pathfinder.FlyNodeEvaluator;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.SwimNodeEvaluator;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.AllFeatures;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate of the pure search: the same A* over the same world, once reading the live grid and once
 * reading a snapshot of it.
 *
 * <p>This is the half of the feature that has nothing to do with regions: if a search over copied
 * sections answers differently from a search over the sections themselves, nothing downstream can be
 * trusted. The two sides differ in the collision getter and in nothing else - same evaluator class,
 * same profile values, same target, same budgets - so a difference can only come from the snapshot.
 *
 * <p>What is compared, from strong to weak: whether a path was found, which target it was for,
 * whether the target was reached, the exact node sequence, and the node count. Ground, water and
 * amphibious searches are deterministic when the inputs are, so all of them are demanded exactly
 * here. Flying has its own gate below, because choosing start candidates is the only place in the
 * whole feature where a random source is involved.
 *
 * <p>The capture covers more chunks than a single search can read: a search stops at its path length,
 * which is shorter than the cube the snapshot is taken for.
 */
@AllFeatures
@DisplayName("path search parity")
class PathSearchParityTest {

    private static final int MIN_Y = -64;
    private static final int HEIGHT = 384;
    private static final int SEA_LEVEL = 62;
    private static final float MAX_PATH_LENGTH = 16.0f;
    private static final int REACH_RANGE = 1;
    private static final int MAX_VISITED_NODES = 256;
    private static final long SEED = 20261129L;
    private static final int CAPTURE_MIN_CHUNK = 1;
    private static final int CAPTURE_MAX_CHUNK = 4;

    private static PalettedContainerFactory factory;

    /**
     * Worlds built by this class, so the four gates do not each rebuild the same terrain.
     *
     * <p>Keyed by family and scenario: the terrain of a case does not depend on the case, and a
     * snapshot of it does not either.
     */
    private static final Map<String, SnapshotGrid> WORLDS = new ConcurrentHashMap<>();

    @BeforeAll
    static void registries() {
        factory = PalettedContainerFactory.create(RegistryHelper.registryAccess());
    }

    @Test
    @DisplayName("six thousand ground searches find the same path on a snapshot and on the grid")
    void groundSearchesAreIdentical() {
        this.runScenarios("walk", 6000, EvaluatorKind.WALK, false, 0);
    }

    @Test
    @DisplayName("the amphibious walker finds the same path on both sides")
    void amphibiousSearchesAreIdentical() {
        this.runScenarios("amphibious", 2000, EvaluatorKind.WALK, true, 11);
    }

    @Test
    @DisplayName("water searches find the same path, breaching and not")
    void waterSearchesAreIdentical() {
        this.runScenarios("swim", 1000, EvaluatorKind.SWIM, false, 23);
        this.runScenarios("swim breaching", 1000, EvaluatorKind.SWIM, true, 29);
    }

    @Test
    @DisplayName("flying searches reach the same target from the same candidates")
    void flyingSearchesAgreeOnWhatMatters() {
        this.runScenarios("fly", 2000, EvaluatorKind.FLY, false, 37);
    }

    /**
     * Runs one family of searches through every scenario and compares the two sides.
     *
     * @param label      name used in the printed summary
     * @param cases      how many searches to compare
     * @param kind       evaluator family under test
     * @param amphibious whether a well behaved mob whose start position is the block it stands on is
     *                   used; for water it means the swimmer may break the surface
     * @param salt       discriminator of this family, so the cases of two families do not collide
     */
    private void runScenarios(
        final String label,
        final int cases,
        final EvaluatorKind kind,
        final boolean amphibious,
        final int salt
    ) {
        final int perScenario = cases / 3;
        int ran = 0;
        int mismatches = 0;
        int found = 0;
        long referenceNodes = 0L;
        long candidateNodes = 0L;
        final StringBuilder failures = new StringBuilder();
        for (int scenario = 0; scenario < 3; scenario++) {
            final Seeded seeded = Seeded.of(SEED).fork(salt * 31L + scenario);
            final SnapshotGrid grid = this.buildWorld(scenario, kind, seeded);
            final SectionSnapshotCache cache = new SectionSnapshotCache();
            final SectionSnapshotCache.Snapshot cold = cache.capture(
                grid, CAPTURE_MIN_CHUNK, CAPTURE_MIN_CHUNK, CAPTURE_MAX_CHUNK, CAPTURE_MAX_CHUNK, 100L);
            assertNotNull(cold, "scenario " + scenario + " must fit the snapshot budget");
            final SectionSnapshotCache.Snapshot warm = cache.capture(
                grid, CAPTURE_MIN_CHUNK, CAPTURE_MIN_CHUNK, CAPTURE_MAX_CHUNK, CAPTURE_MAX_CHUNK, 105L);
            assertNotNull(warm, "the warm capture must fit too");
            assertEquals(0, warm.sectionsCopied(), "the second capture of a quiet world copies nothing");

            for (int index = 0; index < perScenario; index++) {
                final Seeded fork = seeded.fork(1000L + index);
                final BlockPos start = startFor(fork, kind);
                final BlockPos target = targetFor(fork, scenario, kind);
                final FixtureProfile.WorldConstants world =
                    new FixtureProfile.WorldConstants(MIN_Y, HEIGHT, SEA_LEVEL, Seeded.mix(SEED, salt * 100_000L + index));
                final @Nullable Path reference = this.search(new GridRegion(grid), start, target, kind, amphibious, world);
                final @Nullable Path candidate = this.search(
                    new SnapshotRegion(index % 2 == 0 ? cold : warm), start, target, kind, amphibious, world);
                ran++;
                if (reference != null) {
                    found++;
                }
                referenceNodes += reference == null ? 0L : reference.getNodeCount();
                candidateNodes += candidate == null ? 0L : candidate.getNodeCount();
                final @Nullable String difference = describe(reference, candidate);
                if (difference != null) {
                    mismatches++;
                    if (failures.length() < 4000) {
                        failures.append("\n  scenario ").append(scenario).append(" case ").append(index)
                            .append(" start ").append(start).append(" target ").append(target)
                            .append(": ").append(difference);
                    }
                }
            }
        }
        System.out.println(String.format(Locale.ROOT,
            "[tuff-paths] %s parity: %d searches, %d with a path, %d mismatch(es), %d reference node(s), %d snapshot node(s)%s",
            label, ran, found, mismatches, referenceNodes, candidateNodes, failures));
        assertEquals(0, mismatches, "a snapshot search must answer exactly like the grid: " + failures);
        assertTrue(found > 0, "the gate must actually find paths, or it proves nothing");
    }

    /**
     * Compares two results at every level the gate demands.
     *
     * @param reference search over the live grid
     * @param candidate search over the snapshot
     * @return a description of the first difference, or {@code null} when they agree
     */
    private static @Nullable String describe(final @Nullable Path reference, final @Nullable Path candidate) {
        if (reference == null || candidate == null) {
            return reference == candidate ? null
                : "one side found a path, the other did not (grid null=" + (reference == null)
                    + ", snapshot null=" + (candidate == null) + ")";
        }
        if (!reference.getTarget().equals(candidate.getTarget())) {
            return "targets differ: " + reference.getTarget() + " against " + candidate.getTarget();
        }
        if (reference.canReach() != candidate.canReach()) {
            return "reached differs: " + reference.canReach() + " against " + candidate.canReach();
        }
        if (reference.getNodeCount() != candidate.getNodeCount()) {
            return "node counts differ: " + reference.getNodeCount() + " against " + candidate.getNodeCount();
        }
        for (int index = 0; index < reference.getNodeCount(); index++) {
            final Node expected = reference.getNode(index);
            final Node actual = candidate.getNode(index);
            if (expected.x != actual.x || expected.y != actual.y || expected.z != actual.z) {
                return "node " + index + " differs: " + expected.x + "," + expected.y + "," + expected.z
                    + " against " + actual.x + "," + actual.y + "," + actual.z;
            }
        }
        if (!reference.sameAs(candidate)) {
            return "the node lists are not equal although every position is";
        }
        return null;
    }

    /**
     * Runs one search.
     *
     * @param level      world the search reads
     * @param start      where the mob stands
     * @param target     where it wants to go
     * @param kind       evaluator family
     * @param amphibious whether the swimmer may break the surface, or the walker is amphibious
     * @param world      world constants of the case
     * @return the path, or {@code null} when there is none
     */
    private @Nullable Path search(
        final CollisionGetter level,
        final BlockPos start,
        final BlockPos target,
        final EvaluatorKind kind,
        final boolean amphibious,
        final FixtureProfile.WorldConstants world
    ) {
        final NodeEvaluator evaluator = switch (kind) {
            case WALK -> amphibious ? new AmphibiousNodeEvaluator(false) : new WalkNodeEvaluator();
            case SWIM -> new SwimNodeEvaluator(amphibious);
            case FLY -> new FlyNodeEvaluator();
        };
        final FixtureProfile profile = new FixtureProfile(
            0.6f,
            1.8f,
            start.getX() + 0.5,
            start.getY(),
            start.getZ() + 0.5,
            kind != EvaluatorKind.SWIM,
            0.6f,
            3,
            kind == EvaluatorKind.SWIM,
            world
        );
        final PathFinder finder = new PathFinder(evaluator, MAX_VISITED_NODES);
        return finder.findPath(level, profile, Set.of(target), MAX_PATH_LENGTH, REACH_RANGE, 1.0f);
    }

    /**
     * Builds one scenario: a floor, a lake and a mixture of obstacles.
     *
     * @param scenario which obstacle mix to build
     * @param kind     evaluator family the terrain has to suit
     * @param seeded   deterministic random of this scenario
     * @return the world
     */
    private SnapshotGrid buildWorld(final int scenario, final EvaluatorKind kind, final Seeded seeded) {
        return WORLDS.computeIfAbsent(kind.name() + '/' + scenario, ignored -> build(scenario, kind, seeded));
    }

    /**
     * Builds a scenario that is not cached yet.
     *
     * @param scenario which obstacle mix to build
     * @param kind     evaluator family the terrain has to suit
     * @param seeded   deterministic random of this scenario
     * @return the world
     */
    private static SnapshotGrid build(final int scenario, final EvaluatorKind kind, final Seeded seeded) {
        final SnapshotGrid grid = new SnapshotGrid(factory, MIN_Y, HEIGHT);
        for (int chunkX = 0; chunkX < 5; chunkX++) {
            for (int chunkZ = 0; chunkZ < 5; chunkZ++) {
                grid.load(chunkX, chunkZ);
                fillColumn(grid, chunkX, chunkZ, kind);
            }
        }
        for (int chunkX = 0; chunkX < 5; chunkX++) {
            for (int chunkZ = 0; chunkZ < 5; chunkZ++) {
                decorate(grid, chunkX, chunkZ, scenario, seeded);
            }
        }
        return grid;
    }

    /**
     * Builds the base column of one chunk: a floor, and a lake in the middle of the world.
     *
     * @param grid   world being built
     * @param chunkX chunk x
     * @param chunkZ chunk z
     * @param kind   evaluator family
     */
    private static void fillColumn(final SnapshotGrid grid, final int chunkX, final int chunkZ, final EvaluatorKind kind) {
        final BlockState floor = kind == EvaluatorKind.SWIM ? Blocks.SAND.defaultBlockState() : Blocks.STONE.defaultBlockState();
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                final int worldX = chunkX * 16 + x;
                final int worldZ = chunkZ * 16 + z;
                grid.set(worldX, -45, worldZ, floor);
                grid.set(worldX, -46, worldZ, floor);
                grid.set(worldX, -47, worldZ, floor);
                // the lake: two chunks of water the middle of the world sits in
                if (kind == EvaluatorKind.SWIM || isLake(chunkX) && isLake(chunkZ)) {
                    for (int y = -44; y <= -30; y++) {
                        grid.set(worldX, y, worldZ, Blocks.WATER.defaultBlockState());
                    }
                }
            }
        }
    }

    /**
     * Returns whether a chunk is part of the lake.
     *
     * @param chunk chunk coordinate
     * @return {@code true} for the middle chunks
     */
    private static boolean isLake(final int chunk) {
        return chunk == 2 || chunk == 3;
    }

    /**
     * Puts the obstacles of a scenario into one chunk.
     *
     * @param grid     world being built
     * @param chunkX   chunk x
     * @param chunkZ   chunk z
     * @param scenario which obstacle mix to use
     * @param seeded   deterministic random
     */
    private static void decorate(final SnapshotGrid grid, final int chunkX, final int chunkZ, final int scenario, final Seeded seeded) {
        final int baseX = chunkX * 16;
        final int baseZ = chunkZ * 16;
        final int attempts = scenario == 0 ? 18 : scenario == 1 ? 34 : 52;
        for (int attempt = 0; attempt < attempts; attempt++) {
            final int x = baseX + seeded.nextInt(16);
            final int z = baseZ + seeded.nextInt(16);
            final BlockState state = switch (scenario) {
                case 0 -> seeded.pick(List.of(
                    Blocks.STONE.defaultBlockState(),
                    Blocks.STONE.defaultBlockState(),
                    Blocks.OAK_FENCE.defaultBlockState(),
                    Blocks.COBBLESTONE_WALL.defaultBlockState()
                ));
                case 1 -> seeded.pick(List.of(
                    Blocks.STONE.defaultBlockState(),
                    Blocks.OAK_FENCE.defaultBlockState(),
                    Blocks.POWDER_SNOW.defaultBlockState(),
                    Blocks.SCAFFOLDING.defaultBlockState(),
                    Blocks.OAK_TRAPDOOR.defaultBlockState(),
                    Blocks.SWEET_BERRY_BUSH.defaultBlockState()
                ));
                default -> seeded.pick(List.of(
                    Blocks.STONE.defaultBlockState(),
                    Blocks.LAVA.defaultBlockState(),
                    Blocks.HONEY_BLOCK.defaultBlockState(),
                    Blocks.COCOA.defaultBlockState(),
                    Blocks.OAK_FENCE.defaultBlockState()
                ));
            };
            grid.set(x, -44, z, state);
            if (attempt % 4 == 0) {
                // a second layer, so a search has to decide whether to step over or around
                grid.set(x, -43, z, state);
            }
        }
    }

    /**
     * Picks where a case starts.
     *
     * @param seeded deterministic random of the case
     * @param kind   evaluator family
     * @return the start position
     */
    private static BlockPos startFor(final Seeded seeded, final EvaluatorKind kind) {
        final int x = 32 + seeded.nextInt(16);
        final int z = 32 + seeded.nextInt(16);
        return switch (kind) {
            case SWIM -> new BlockPos(x, -40, z);
            case FLY -> new BlockPos(x, -24 + seeded.nextInt(6), z);
            case WALK -> new BlockPos(x, -44, z);
        };
    }

    /**
     * Picks where a case wants to go.
     *
     * @param seeded   deterministic random of the case
     * @param scenario which obstacle mix the world has
     * @param kind     evaluator family
     * @return the target position
     */
    private static BlockPos targetFor(final Seeded seeded, final int scenario, final EvaluatorKind kind) {
        final int x = 32 + seeded.nextInt(16);
        final int z = 32 + seeded.nextInt(16);
        return switch (kind) {
            case SWIM -> new BlockPos(x, -40, z);
            case FLY -> new BlockPos(x, -24 + seeded.nextInt(6), z);
            case WALK -> new BlockPos(x, scenario == 2 && seeded.chance(30) ? -43 : -44, z);
        };
    }

    /**
     * Evaluator families the gate covers.
     */
    private enum EvaluatorKind {
        WALK,
        SWIM,
        FLY
    }
}
