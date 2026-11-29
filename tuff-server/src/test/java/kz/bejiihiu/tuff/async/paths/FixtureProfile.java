package kz.bejiihiu.tuff.async.paths;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingProfile;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

/**
 * A mob as plain values, so the pure search can be compared without a mob.
 *
 * <p>The two sides of the parity gate differ in the world they read and in nothing else, so the
 * profile is built from the same numbers twice. Its collision answer uses the production snapshot
 * context, which is the piece the offloaded search adds, so the gate also covers the shapes that
 * depend on it.
 */
final class FixtureProfile implements PathfindingProfile {

    private final float bbWidth;
    private final float bbHeight;
    private final AABB boundingBox;
    private final double x;
    private final double y;
    private final double z;
    private final boolean onGround;
    private final float maxUpStep;
    private final int maxFallDistance;
    private final boolean inWater;
    private final int minY;
    private final int height;
    private final int seaLevel;
    private final long seed;
    private final float[] malus = new float[PathType.values().length];
    private final SnapshotCollisionContext collisionContext;
    private @Nullable RandomSource random;

    /**
     * Creates a profile.
     *
     * @param width     width of the mob
     * @param height    height of the mob
     * @param posX      where it stands
     * @param posY      where it stands, vertically
     * @param posZ      where it stands
     * @param onGround  whether it stands on the ground
     * @param maxUpStep how high it steps
     * @param maxFall   how far it may fall
     * @param inWater   whether it is in water
     * @param world     world constants of the level
     */
    FixtureProfile(
        final float width,
        final float height,
        final double posX,
        final double posY,
        final double posZ,
        final boolean onGround,
        final float maxUpStep,
        final int maxFall,
        final boolean inWater,
        final WorldConstants world
    ) {
        this.bbWidth = width;
        this.bbHeight = height;
        this.boundingBox = AABB.ofSize(new Vec3(posX, posY, posZ), width, height, width).move(0.0, height / 2.0, 0.0);
        this.x = posX;
        this.y = posY;
        this.z = posZ;
        this.onGround = onGround;
        this.maxUpStep = maxUpStep;
        this.maxFallDistance = maxFall;
        this.inWater = inWater;
        this.minY = world.minY();
        this.height = world.height();
        this.seaLevel = world.seaLevel();
        this.seed = world.seed();
        for (final PathType pathType : PathType.values()) {
            this.malus[pathType.ordinal()] = pathType.getMalus();
        }
        this.collisionContext = new SnapshotCollisionContext(false, posY, null, fluid -> false);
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
        return Mth.floor(this.y);
    }

    @Override
    public BlockPos blockPosition() {
        return BlockPos.containing(this.x, this.y, this.z);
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
        return false;
    }

    @Override
    public boolean isInWater() {
        return this.inWater;
    }

    @Override
    public boolean isInFloatableFluid() {
        return false;
    }

    @Override
    public boolean isDescending() {
        return false;
    }

    @Override
    public boolean isHoldingItem(final Item item) {
        return false;
    }

    @Override
    public float getPathfindingMalus(final PathType pathType) {
        return this.malus[pathType.ordinal()];
    }

    @Override
    public void setPathfindingMalus(final PathType pathType, final float value) {
        this.malus[pathType.ordinal()] = value;
    }

    @Override
    public RandomSource getRandom() {
        RandomSource source = this.random;
        if (source == null) {
            source = RandomSource.create(this.seed);
            this.random = source;
        }
        return source;
    }

    @Override
    public void onPathfindingStart() {
    }

    @Override
    public void onPathfindingDone() {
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

    /**
     * The world numbers both sides of a case share.
     *
     * @param minY     lowest block of the world
     * @param height   height of the world in blocks
     * @param seaLevel sea level of the world
     * @param seed     seed of the search random source
     */
    record WorldConstants(int minY, int height, int seaLevel, long seed) {
    }
}
