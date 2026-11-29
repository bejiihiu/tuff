package kz.bejiihiu.tuff.async.paths;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

/**
 * The reference world of the pure search gate: the live grid, read block by block.
 *
 * <p>It answers exactly what {@code PathNavigationRegion} answers over a loaded chunk - a state read
 * outside the build height is air, a chunk that is not loaded is air for a state read and
 * {@code null} for the "if loaded" read - so a search over it is the synchronous search, without a
 * server to build one.
 */
final class GridRegion implements CollisionGetter {

    private final SnapshotGrid grid;

    /**
     * Wraps the live grid.
     *
     * @param grid world the search reads
     */
    GridRegion(final SnapshotGrid grid) {
        this.grid = grid;
    }

    @Override
    public @Nullable BlockEntity getBlockEntity(final BlockPos pos) {
        return null;
    }

    @Override
    public BlockState getBlockState(final BlockPos pos) {
        if (this.isOutsideBuildHeight(pos)) {
            return Blocks.AIR.defaultBlockState();
        }
        return this.grid.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4) ? this.grid.state(pos.getX(), pos.getY(), pos.getZ())
            : Blocks.AIR.defaultBlockState();
    }

    @Override
    public @Nullable BlockState getBlockStateIfLoaded(final BlockPos pos) {
        if (this.isOutsideBuildHeight(pos)) {
            return Blocks.AIR.defaultBlockState();
        }
        return this.grid.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4) ? this.grid.state(pos.getX(), pos.getY(), pos.getZ()) : null;
    }

    @Override
    public @Nullable FluidState getFluidIfLoaded(final BlockPos pos) {
        if (this.isOutsideBuildHeight(pos)) {
            return Fluids.EMPTY.defaultFluidState();
        }
        return this.grid.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4) ? this.grid.fluid(pos.getX(), pos.getY(), pos.getZ()) : null;
    }

    @Override
    public FluidState getFluidState(final BlockPos pos) {
        if (this.isOutsideBuildHeight(pos)) {
            return Fluids.EMPTY.defaultFluidState();
        }
        return this.grid.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)
            ? this.grid.fluid(pos.getX(), pos.getY(), pos.getZ())
            : Fluids.EMPTY.defaultFluidState();
    }

    @Override
    public WorldBorder getWorldBorder() {
        return this.grid.liveBorder();
    }

    @Override
    public @Nullable BlockGetter getChunkForCollisions(final int chunkX, final int chunkZ) {
        return this;
    }

    @Override
    public List<VoxelShape> getEntityCollisions(final @Nullable Entity source, final AABB testArea) {
        return List.of();
    }

    @Override
    public int getMinY() {
        return this.grid.minY();
    }

    @Override
    public int getHeight() {
        return this.grid.height();
    }
}
