package kz.bejiihiu.tuff.async.paths;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

/**
 * The world a search reads when it runs off the region: copied sections, nothing live.
 *
 * <p>It answers what {@code PathNavigationRegion} answers, with one deliberate difference that is
 * written down where it matters: a position outside the captured cube or in a chunk that was not
 * loaded is air, a position in a chunk that was not loaded is {@code null} for the "if loaded" read,
 * and the world border is the frozen one.
 *
 * <p>An instance belongs to one search and is thrown away with it. Nothing in it can reach a level,
 * a chunk or an entity, so a worker cannot accidentally read the region's state.
 */
final class SnapshotRegion implements CollisionGetter {

    private final SectionSnapshotCache.Snapshot snapshot;

    /**
     * Wraps a captured snapshot.
     *
     * @param snapshot copies this region answers from
     */
    SnapshotRegion(final SectionSnapshotCache.Snapshot snapshot) {
        this.snapshot = snapshot;
    }

    @Override
    public @Nullable BlockEntity getBlockEntity(final BlockPos pos) {
        // pathfinding never reads a block entity; giving one out would hand a worker live state
        return null;
    }

    @Override
    public BlockState getBlockState(final BlockPos pos) {
        return this.snapshot.getBlockState(pos.getX(), pos.getY(), pos.getZ());
    }

    @Override
    public @Nullable BlockState getBlockStateIfLoaded(final BlockPos pos) {
        return this.snapshot.getBlockStateIfLoaded(pos.getX(), pos.getY(), pos.getZ());
    }

    @Override
    public @Nullable FluidState getFluidIfLoaded(final BlockPos pos) {
        return this.snapshot.getFluidIfLoaded(pos.getX(), pos.getY(), pos.getZ());
    }

    @Override
    public FluidState getFluidState(final BlockPos pos) {
        return this.snapshot.getFluidState(pos.getX(), pos.getY(), pos.getZ());
    }

    @Override
    public WorldBorder getWorldBorder() {
        return this.snapshot.border();
    }

    @Override
    public @Nullable BlockGetter getChunkForCollisions(final int chunkX, final int chunkZ) {
        // a collision walk only asks the answer for block states, and this region answers those from
        // the copies; handing itself back keeps the per chunk cache of the walk meaningful
        return this;
    }

    @Override
    public List<VoxelShape> getEntityCollisions(final @Nullable Entity source, final AABB testArea) {
        // nothing else moves in a snapshot, exactly like the region view the vanilla search builds
        return List.of();
    }

    @Override
    public int getMinY() {
        return this.snapshot.minY();
    }

    @Override
    public int getHeight() {
        return this.snapshot.height();
    }
}
