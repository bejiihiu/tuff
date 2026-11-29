package kz.bejiihiu.tuff.async.paths;

import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

/**
 * The collision context a search would have built from the mob, kept as values.
 *
 * <p>{@code CollisionContext.of(entity)} is what the synchronous search hands to every block shape,
 * and it reads the entity: whether it is pressing down, where its feet are, what it holds, and
 * whether it swims on the top of a liquid. Those are exactly the reads that make a block shape differ
 * between two mobs, and they are all captured, so a snapshot answers the same shapes for the same
 * mob.
 */
final class SnapshotCollisionContext implements CollisionContext {

    private final boolean descending;
    private final double entityBottom;
    private final @Nullable Item held;
    private final Predicate<FluidState> standsOnFluid;

    /**
     * Creates a context from captured values.
     *
     * @param descending    whether the mob is pressing down
     * @param entityBottom  bottom of the mob, for the "is above" question of a shape
     * @param held          item in the main hand, or {@code null} when the hand is empty
     * @param standsOnFluid whether the mob may stand on a given fluid
     */
    SnapshotCollisionContext(
        final boolean descending,
        final double entityBottom,
        final @Nullable Item held,
        final Predicate<FluidState> standsOnFluid
    ) {
        this.descending = descending;
        this.entityBottom = entityBottom;
        this.held = held;
        this.standsOnFluid = standsOnFluid;
    }

    @Override
    public boolean isDescending() {
        return this.descending;
    }

    @Override
    public boolean isAbove(final VoxelShape shape, final BlockPos pos, final boolean defaultValue) {
        return this.entityBottom > pos.getY() + shape.max(Direction.Axis.Y) - 1.0e-5f;
    }

    @Override
    public boolean isHoldingItem(final Item item) {
        return this.held == item;
    }

    @Override
    public boolean alwaysCollideWithFluid() {
        return false;
    }

    @Override
    public boolean canStandOnFluid(final FluidState fluidStateAbove, final FluidState fluid) {
        return this.standsOnFluid.test(fluid) && !fluidStateAbove.getType().isSame(fluid.getType());
    }

    @Override
    public VoxelShape getCollisionShape(final BlockState state, final CollisionGetter collisionGetter, final BlockPos pos) {
        return state.getCollisionShape(collisionGetter, pos, this);
    }
}
