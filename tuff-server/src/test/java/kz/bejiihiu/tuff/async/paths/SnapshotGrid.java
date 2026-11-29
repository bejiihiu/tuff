package kz.bejiihiu.tuff.async.paths;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;

/**
 * A world made of sections the test writes by hand.
 *
 * <p>It is the whole world the parity and cache gates need: the cache reads it exactly like a level,
 * and a search reads the resulting snapshot exactly like a region view. Nothing here is a server, so
 * a test can build the same terrain twice and compare what two searches make of it.
 */
final class SnapshotGrid implements SectionSnapshotCache.CaptureSource {

    private final PalettedContainerFactory factory;
    private final Map<Long, PalettedContainer<BlockState>> sections = new HashMap<>();
    private final Map<Long, Integer> highest = new HashMap<>();
    private final Set<Long> loaded = new HashSet<>();
    private final int minY;
    private final int height;
    private final WorldBorder border = new WorldBorder();

    /**
     * Creates an empty grid.
     *
     * @param factory palette factory, from the test registries
     * @param minY    lowest block of the world
     * @param height  height of the world in blocks
     */
    SnapshotGrid(final PalettedContainerFactory factory, final int minY, final int height) {
        this.factory = factory;
        this.minY = minY;
        this.height = height;
    }

    /**
     * Marks a chunk as loaded, which is what makes its sections answer at all.
     *
     * @param chunkX chunk x
     * @param chunkZ chunk z
     * @return this grid
     */
    SnapshotGrid load(final int chunkX, final int chunkZ) {
        this.loaded.add(pack(chunkX, chunkZ));
        return this;
    }

    /**
     * Writes a block into the grid, loading its chunk and creating its section if needed.
     *
     * @param x     block x
     * @param y     block y
     * @param z     block z
     * @param state state to write
     * @return this grid
     */
    SnapshotGrid set(final int x, final int y, final int z, final BlockState state) {
        this.load(x >> 4, z >> 4);
        final int sectionIndex = (y - this.minY) >> 4;
        final long chunkKey = pack(x >> 4, z >> 4);
        final long key = pack(x >> 4, z >> 4, sectionIndex);
        final PalettedContainer<BlockState> container = this.sections.computeIfAbsent(key, ignored -> this.factory.createForBlockStates());
        this.highest.merge(chunkKey, sectionIndex, Math::max);
        container.set(x & 15, y & 15, z & 15, state);
        return this;
    }

    /**
     * Reads a block straight out of the live grid, which is the reference a snapshot is compared to.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @return the state, air when nothing was written
     */
    BlockState state(final int x, final int y, final int z) {
        final @Nullable PalettedContainer<BlockState> container = this.sections.get(pack(x >> 4, z >> 4, (y - this.minY) >> 4));
        return container == null
            ? Blocks.AIR.defaultBlockState()
            : container.get(x & 15, y & 15, z & 15);
    }

    /**
     * Reads the fluid of a block of the live grid.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @return the fluid state
     */
    FluidState fluid(final int x, final int y, final int z) {
        return this.state(x, y, z).getFluidState();
    }

    /**
     * Returns the container behind a section, so a test can change the world under a snapshot.
     *
     * @param chunkX       chunk x
     * @param chunkZ       chunk z
     * @param sectionIndex section index from the bottom
     * @return the container, or {@code null} when nothing was written there
     */
    @Nullable PalettedContainer<BlockState> container(final int chunkX, final int chunkZ, final int sectionIndex) {
        return this.sections.get(pack(chunkX, chunkZ, sectionIndex));
    }

    @Override
    public boolean isChunkLoaded(final int chunkX, final int chunkZ) {
        return this.loaded.contains(pack(chunkX, chunkZ));
    }

    @Override
    public int highestFilledSectionIndex(final int chunkX, final int chunkZ) {
        return this.highest.getOrDefault(pack(chunkX, chunkZ), -1);
    }

    @Override
    public @Nullable PalettedContainer<BlockState> states(final int chunkX, final int chunkZ, final int sectionIndex) {
        return this.sections.get(pack(chunkX, chunkZ, sectionIndex));
    }

    @Override
    public int minY() {
        return this.minY;
    }

    @Override
    public int height() {
        return this.height;
    }

    @Override
    public WorldBorder border() {
        return this.border;
    }

    /**
     * Returns the mutable border, so a test can move it after a capture.
     *
     * @return the live border of this grid
     */
    WorldBorder liveBorder() {
        return this.border;
    }

    /**
     * Turns a position into the section key of this grid.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @return the key
     */
    long sectionKey(final int x, final int y, final int z) {
        return pack(x >> 4, z >> 4, (y - this.minY) >> 4);
    }

    private static long pack(final int chunkX, final int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    private static long pack(final int chunkX, final int chunkZ, final int sectionIndex) {
        return (((long) chunkX << 40) | ((long) chunkZ << 16) | (sectionIndex & 0xFFFFL));
    }

    /**
     * Returns the block position of a grid coordinate, for a message.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @return the position
     */
    static BlockPos at(final int x, final int y, final int z) {
        return new BlockPos(x, y, z);
    }
}
