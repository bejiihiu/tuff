package kz.bejiihiu.tuff.async.redstone;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ScheduledTickAccess;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.jspecify.annotations.Nullable;
import org.mockito.Mockito;

/**
 * A block map that behaves like the read path of a level, with or without the cascade memo.
 *
 * <p>This is the "fake {@code BlockGetter}" the shape gate needs: eight real methods over a {@code HashMap},
 * no chunk, no world, no region. The level the wire code is handed is a mock that forwards
 * {@code getBlockState} here, so every state a shape or a power computation sees comes out of this map.
 *
 * <p>{@link #read} mirrors the two lines the patch adds to {@code Level.getBlockState}: ask the memo first,
 * and remember what the chunk answered on a miss. {@link #write} mirrors {@code Level.setBlock} and
 * Alternate Current's section write: the state lands in the map and in the memo, so a read after a write
 * sees the write. With {@code redstone == null} it is the unpatched path: every read goes to the map.
 */
final class WireWorld implements BlockGetter {

    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    private final Map<BlockPos, BlockState> states = new HashMap<>();
    private final @Nullable RedstoneRegionState redstone;
    private final Level level;
    private final ScheduledTickAccess ticks = Mockito.mock(ScheduledTickAccess.class);
    private long chunkReads;

    /**
     * Creates a world.
     *
     * @param redstone the region state whose memo is used, or {@code null} for the unpatched path
     */
    WireWorld(final @Nullable RedstoneRegionState redstone) {
        this.redstone = redstone;
        this.level = Mockito.mock(Level.class, Mockito.withSettings().stubOnly());
        Mockito.when(this.level.getBlockState(Mockito.any(BlockPos.class))).thenAnswer(call -> this.read(call.getArgument(0)));
        Mockito.when(this.level.getBlockStateIfLoaded(Mockito.any(BlockPos.class))).thenAnswer(call -> this.read(call.getArgument(0)));
        if (redstone != null) {
            // the fixture has no region: every position in its map is "owned" unless a test says otherwise
            redstone.ownership = (levelAt, pos) -> true;
        }
    }

    Level level() {
        return this.level;
    }

    /**
     * Overrides which positions the memo is allowed to remember.
     *
     * @param ownership ownership check to use
     * @throws IllegalStateException if this world has no region state
     */
    void owner(final RedstoneRegionState.Ownership ownership) {
        if (this.redstone == null) {
            throw new IllegalStateException("no region state in this world");
        }
        this.redstone.ownership = ownership;
    }

    ScheduledTickAccess ticks() {
        return this.ticks;
    }

    long chunkReads() {
        return this.chunkReads;
    }

    /**
     * The patched read path: memo first, then the map, and remember the answer for the rest of the cascade.
     *
     * @param  pos position to read
     * @return     the state stored there, or air
     */
    BlockState read(final BlockPos pos) {
        if (this.redstone != null) {
            final @Nullable BlockState cached = this.redstone.readMemo(pos);
            if (cached != null) {
                return cached;
            }
        }

        this.chunkReads++;
        final @Nullable BlockState stored = this.states.get(pos);
        final BlockState state = stored == null ? AIR : stored;
        if (this.redstone != null) {
            this.redstone.rememberRead(this.level, pos, state);
        }
        return state;
    }

    /**
     * The patched write path: the state lands in the world and in the memo of the running cascade.
     *
     * @param pos   position that changed
     * @param state state now stored there
     */
    void write(final BlockPos pos, final BlockState state) {
        this.states.put(pos.immutable(), state);
        if (this.redstone != null) {
            this.redstone.publishWrite(pos, state);
        }
    }

    /**
     * Installs a state outside a cascade, the way a builder or a chunk load would.
     *
     * @param pos   position
     * @param state state
     */
    void put(final BlockPos pos, final BlockState state) {
        this.states.put(pos.immutable(), state);
    }

    /**
     * Reads a state without touching the memo, for a test assertion.
     *
     * @param  pos position
     * @return     the state stored there, or air
     */
    BlockState stored(final BlockPos pos) {
        final @Nullable BlockState stored = this.states.get(pos);
        return stored == null ? AIR : stored;
    }

    @Override
    public @Nullable BlockEntity getBlockEntity(final BlockPos pos) {
        return null;
    }

    @Override
    public BlockState getBlockState(final BlockPos pos) {
        return this.read(pos);
    }

    @Override
    public @Nullable BlockState getBlockStateIfLoaded(final BlockPos pos) {
        return this.read(pos);
    }

    @Override
    public @Nullable FluidState getFluidIfLoaded(final BlockPos pos) {
        return null;
    }

    @Override
    public FluidState getFluidState(final BlockPos pos) {
        return Fluids.EMPTY.defaultFluidState();
    }

    @Override
    public int getHeight() {
        return 384;
    }

    @Override
    public int getMinY() {
        return -64;
    }
}
