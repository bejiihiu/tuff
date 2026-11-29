package kz.bejiihiu.tuff.async.paths;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingProfile;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

/**
 * The mob as values: everything a search asked of the live entity, captured before the search leaves
 * the region.
 *
 * <p>This is what makes an offloaded search possible at all. The evaluators read the mob's size, its
 * position, what it may step on and what each path type costs it; none of that is asserted to be
 * stable while the mob ticks, so the capture happens on the region and the search works from the
 * copy. The pathfinding hooks of the mob - the ones that adjust its own malus before and after a
 * search - run on the region, in vanilla's order, and the copy keeps what they left behind.
 *
 * <p>Two reads need care and are handled here rather than passed through:
 *
 * <ul>
 *   <li>the malus is a copy of every path type, so an evaluator that adjusts it (the amphibious one
 *       does) adjusts the copy and never the mob;
 *   <li>the random source is built from a seed taken on the region, so a flying mob's start candidates
 *       are chosen from a source no other thread touches.
 * </ul>
 */
final class SnapshotPathfindingProfile implements PathfindingProfile {

    /**
     * Salt mixed into the random seed, so a snapshot search does not repeat the seed the live source
     * would have produced from the same tick.
     */
    private static final long RANDOM_SALT = 0x9E3779B97F4A7C15L;

    private final float bbWidth;
    private final float bbHeight;
    private final AABB boundingBox;
    private final double x;
    private final double y;
    private final double z;
    private final int blockY;
    private final BlockPos blockPosition;
    private final boolean onGround;
    private final float maxUpStep;
    private final int maxFallDistance;
    private final boolean canStandOnWater;
    private final boolean canStandOnLava;
    private final boolean inWater;
    private final boolean inFloatableFluid;
    private final boolean descending;
    private final @Nullable Item held;
    private final float[] malus;
    private final int minY;
    private final int height;
    private final int seaLevel;
    private final long randomSeed;
    private final SnapshotCollisionContext collisionContext;
    private @Nullable RandomSource random;

    private SnapshotPathfindingProfile(final Mob mob, final long randomSeed) {
        this.bbWidth = mob.getBbWidth();
        this.bbHeight = mob.getBbHeight();
        this.boundingBox = mob.getBoundingBox();
        this.x = mob.getX();
        this.y = mob.getY();
        this.z = mob.getZ();
        this.blockY = mob.getBlockY();
        this.blockPosition = mob.blockPosition();
        this.onGround = mob.onGround();
        this.maxUpStep = mob.maxUpStep();
        this.maxFallDistance = mob.getMaxFallDistance();
        this.canStandOnWater = mob.canStandOnFluid(Fluids.WATER.defaultFluidState());
        this.canStandOnLava = mob.canStandOnFluid(Fluids.LAVA.defaultFluidState());
        this.inWater = mob.isInWater();
        this.inFloatableFluid = mob.isInFloatableFluid();
        this.descending = mob.isDescending();
        this.held = mob.getMainHandItem().isEmpty() ? null : mob.getMainHandItem().getItem();
        this.minY = mob.level().getMinY();
        this.height = mob.level().getHeight();
        this.seaLevel = mob.level() instanceof ServerLevel serverLevel ? serverLevel.getSeaLevel() : 0;
        this.randomSeed = randomSeed;
        this.malus = new float[PathType.values().length];
        this.collisionContext = new SnapshotCollisionContext(this.descending, this.y, this.held, this::standsOnFluid);
    }

    /**
     * Captures a mob for a search that will run elsewhere.
     *
     * <p>Must be called on the region thread that owns the mob, and runs the mob's pathfinding hooks
     * in vanilla's order: start, copy the malus the hook left behind, done. The mob ends up in the
     * same state the synchronous search would have left it in, and the copy carries the malus the
     * search would have used.
     *
     * @param mob  mob the search is for
     * @param seed seed of the search random source
     * @return the captured profile
     */
    static SnapshotPathfindingProfile capture(final Mob mob, final long seed) {
        final SnapshotPathfindingProfile profile = new SnapshotPathfindingProfile(mob, seed);
        mob.onPathfindingStart();
        try {
            for (final PathType pathType : PathType.values()) {
                profile.malus[pathType.ordinal()] = mob.getPathfindingMalus(pathType);
            }
        } finally {
            mob.onPathfindingDone();
        }
        return profile;
    }

    /**
     * Builds the seed of a search.
     *
     * <p>Taken from the mob and the tick so two searches of the same mob in different ticks do not
     * draw the same candidates, and so a replay of one tick does.
     *
     * @param mob  mob the search is for
     * @param tick tick the search was requested in
     * @return the seed
     */
    static long seed(final Mob mob, final int tick) {
        return mob.getUUID().getMostSignificantBits()
            ^ Long.rotateLeft(mob.getUUID().getLeastSignificantBits(), 17)
            ^ ((long) tick << 32)
            ^ RANDOM_SALT;
    }

    @Override
    public float getBbWidth() {
        return this.bbWidth;
    }

    @Override
    public float getBbHeight() {
        return this.bbHeight;
    }

    @Override
    public AABB getBoundingBox() {
        return this.boundingBox;
    }

    @Override
    public double getX() {
        return this.x;
    }

    @Override
    public double getY() {
        return this.y;
    }

    @Override
    public double getZ() {
        return this.z;
    }

    @Override
    public int getBlockY() {
        return this.blockY;
    }

    @Override
    public BlockPos blockPosition() {
        return this.blockPosition;
    }

    @Override
    public boolean onGround() {
        return this.onGround;
    }

    @Override
    public float maxUpStep() {
        return this.maxUpStep;
    }

    @Override
    public int getMaxFallDistance() {
        return this.maxFallDistance;
    }

    @Override
    public boolean canStandOnFluid(final FluidState fluid) {
        // vanilla answers this by a tag test, so two answers describe every mob that walks on a liquid
        if (fluid.is(FluidTags.WATER)) {
            return this.canStandOnWater;
        }
        if (fluid.is(FluidTags.LAVA)) {
            return this.canStandOnLava;
        }
        return false;
    }

    @Override
    public boolean isInWater() {
        return this.inWater;
    }

    @Override
    public boolean isInFloatableFluid() {
        return this.inFloatableFluid;
    }

    @Override
    public boolean isDescending() {
        return this.descending;
    }

    @Override
    public boolean isHoldingItem(final Item item) {
        return this.held == item;
    }

    @Override
    public float getPathfindingMalus(final PathType pathType) {
        return this.malus[pathType.ordinal()];
    }

    @Override
    public void setPathfindingMalus(final PathType pathType, final float malus) {
        // writes the copy: the mob keeps whatever the capture took from it
        this.malus[pathType.ordinal()] = malus;
    }

    @Override
    public RandomSource getRandom() {
        RandomSource source = this.random;
        if (source == null) {
            // built here, on the thread that owns the search, from a seed taken on the region
            source = RandomSource.create(this.randomSeed);
            this.random = source;
        }
        return source;
    }

    @Override
    public void onPathfindingStart() {
        // the hooks already ran on the region, around the capture
    }

    @Override
    public void onPathfindingDone() {
        // nothing to undo: the mob was never changed by this search
    }

    @Override
    public int getMinY() {
        return this.minY;
    }

    @Override
    public int getHeight() {
        return this.height;
    }

    @Override
    public int getSeaLevel() {
        return this.seaLevel;
    }

    @Override
    public boolean noCollision(final CollisionGetter level, final AABB box) {
        for (final VoxelShape shape : level.getBlockCollisionsFromContext(this.collisionContext, box)) {
            if (!shape.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private boolean standsOnFluid(final FluidState fluid) {
        return this.canStandOnFluid(fluid);
    }
}
