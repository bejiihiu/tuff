package kz.bejiihiu.tuff.async.paths;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.jspecify.annotations.Nullable;

/**
 * Copies of world sections, kept for a few ticks and handed out to searches that run off the region.
 *
 * <p>The unit of the copy is a section: a search reads single blocks, but a block is a few bytes
 * inside a palette that is expensive to build. Copying the palette once and reusing it across the
 * mobs and ticks that read the same terrain is what makes an offloaded search cheaper than the copies
 * it needs: a farm of two hundred mobs standing in nine chunks pays for those nine chunks once, not
 * two hundred times a tick.
 *
 * <p>An entry lives {@value #SECTION_LIFETIME_TICKS} ticks and dies earlier when the region changes
 * the section it came from. A request that would have to copy more than the budget refuses instead of
 * waiting: a snapshot that is too expensive is not a snapshot, and the caller searches inline.
 *
 * <p>A capture never reads the live world from anything but the region thread, and a captured
 * snapshot never reads it again: everything a worker touches is in the copy.
 */
public final class SectionSnapshotCache {

    /**
     * How long a copied section may be reused, in ticks.
     *
     * <p>Long enough that a mob walking through terrain pays for it once per few ticks, short enough
     * that a section nothing invalidated cannot describe the world for long.
     */
    public static final int SECTION_LIFETIME_TICKS = 40;

    /**
     * How many sections may stay resident per level.
     *
     * <p>Most sections of a world are single-value palettes and cost almost nothing; the budget is
     * there so a pathological terrain cannot pin an unbounded heap. A typical overworld cube of a
     * walking mob needs one to two hundred of them.
     */
    public static final int MAX_CACHED_SECTIONS = 2048;

    /**
     * How many sections one request may copy.
     *
     * <p>A request that needs more than this describes a search whose snapshot would cost more than
     * the search, so it stays on the region.
     */
    public static final int MAX_SECTIONS_PER_CAPTURE = 512;

    private final Map<Long, Entry> entries = new LinkedHashMap<>(256);
    private long lastTick = Long.MIN_VALUE;

    /**
     * Returns what a capture reads from the world.
     *
     * <p>The seam exists so a test can capture from a plain grid of sections, and so the production
     * source is the only class that knows about a server level.
     */
    public interface CaptureSource {

        /**
         * Returns whether a chunk is loaded and may be read.
         *
         * @param chunkX chunk x
         * @param chunkZ chunk z
         * @return {@code true} when the chunk is present
         */
        boolean isChunkLoaded(int chunkX, int chunkZ);

        /**
         * Returns the highest section index of a chunk that may hold a block.
         *
         * @param chunkX chunk x
         * @param chunkZ chunk z
         * @return the index, or {@code -1} when the chunk holds nothing
         */
        int highestFilledSectionIndex(int chunkX, int chunkZ);

        /**
         * Returns the block states of one section, or {@code null} when it holds nothing.
         *
         * @param chunkX       chunk x
         * @param chunkZ       chunk z
         * @param sectionIndex index counted from the bottom of the world
         * @return the states, or {@code null} when the section is absent or empty
         */
        @Nullable PalettedContainer<BlockState> states(int chunkX, int chunkZ, int sectionIndex);

        /**
         * Returns the lowest block of the world.
         *
         * @return the minimum y
         */
        int minY();

        /**
         * Returns the height of the world in blocks.
         *
         * @return the height
         */
        int height();

        /**
         * Returns the live border, which the capture copies.
         *
         * @return the border of the level
         */
        WorldBorder border();
    }

    /**
     * Drops the copy of the section that contains a position.
     *
     * <p>Called from the block update of the region that owns it, which is the only place that knows
     * a section changed.
     *
     * @param pos position that changed
     */
    public void invalidate(final BlockPos pos) {
        this.entries.remove(SectionPos.asLong(SectionPos.blockToSectionCoord(pos.getX()), SectionPos.blockToSectionCoord(pos.getY()), SectionPos.blockToSectionCoord(pos.getZ())));
    }

    /**
     * Returns how many sections are resident.
     *
     * @return the number of cached sections
     */
    public int size() {
        return this.entries.size();
    }

    /**
     * Captures the sections a search cube may read.
     *
     * <p>The cube is given in chunks because that is the granularity of the world: a search reads
     * whole chunk columns, from the bottom of the world to the top, exactly like
     * {@code PathNavigationRegion} does.
     *
     * @param source    world the sections are copied from
     * @param minChunkX first chunk of the cube
     * @param minChunkZ first chunk of the cube
     * @param maxChunkX last chunk of the cube
     * @param maxChunkZ last chunk of the cube
     * @param tick      tick the capture happens in
     * @return the snapshot, or {@code null} when it would cost more than the budget allows
     * @throws IllegalArgumentException if the cube is empty
     */
    @SuppressWarnings("unchecked") // the palette array is written index by index and never handed out
    public @Nullable Snapshot capture(
        final CaptureSource source,
        final int minChunkX,
        final int minChunkZ,
        final int maxChunkX,
        final int maxChunkZ,
        final long tick
    ) {
        final int chunksX = maxChunkX - minChunkX + 1;
        final int chunksZ = maxChunkZ - minChunkZ + 1;
        if (chunksX <= 0 || chunksZ <= 0) {
            throw new IllegalArgumentException("empty capture cube");
        }
        this.evictExpired(tick);
        final int minY = source.minY();
        final LevelHeightAccessor heights = LevelHeightAccessor.create(minY, source.height());
        final int sectionCount = heights.getSectionsCount();
        final ChunkSnapshot[] grid = new ChunkSnapshot[chunksX * chunksZ];
        int copied = 0;
        int reused = 0;
        long bytes = 0L;

        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                if (!source.isChunkLoaded(chunkX, chunkZ)) {
                    // an unloaded chunk is not air: the search has to see "not loaded", which vanilla
                    // turns into a blocked path type
                    continue;
                }
                final int highest = Math.min(sectionCount - 1, source.highestFilledSectionIndex(chunkX, chunkZ));
                if (highest < 0) {
                    // a loaded but empty chunk: everything in it is air, and that is worth recording
                    // as a present chunk without copying anything
                    grid[this.indexOf(chunkX, chunkZ, minChunkX, minChunkZ, chunksZ)] = ChunkSnapshot.EMPTY;
                    continue;
                }
                final PalettedContainer<BlockState>[] sections = new PalettedContainer[sectionCount];
                boolean any = false;
                for (int index = 0; index <= highest; index++) {
                    final @Nullable PalettedContainer<BlockState> section = source.states(chunkX, chunkZ, index);
                    if (section == null || !section.maybeHas(state -> !state.isAir())) {
                        continue;
                    }
                    final long key = SectionPos.asLong(chunkX, heights.getSectionYFromSectionIndex(index), chunkZ);
                    final @Nullable Entry cached = this.entries.get(key);
                    if (cached != null && tick - cached.tick() <= SECTION_LIFETIME_TICKS) {
                        sections[index] = cached.states();
                        reused++;
                        any = true;
                        continue;
                    }
                    if (copied >= MAX_SECTIONS_PER_CAPTURE) {
                        // over budget: the caller searches on the region instead of waiting for room
                        return null;
                    }
                    while (this.entries.size() >= MAX_CACHED_SECTIONS) {
                        // the oldest copy goes first; a search already running holds its own reference,
                        // so dropping the cache entry never changes a result that is in flight
                        this.entries.remove(this.entries.keySet().iterator().next());
                    }
                    final PalettedContainer<BlockState> states = section.copy();
                    final Entry entry = new Entry(states, tick, states.getSerializedSize());
                    this.entries.put(key, entry);
                    sections[index] = states;
                    copied++;
                    bytes += entry.bytes();
                    any = true;
                }
                if (any) {
                    grid[this.indexOf(chunkX, chunkZ, minChunkX, minChunkZ, chunksZ)] = new ChunkSnapshot(sections);
                } else {
                    grid[this.indexOf(chunkX, chunkZ, minChunkX, minChunkZ, chunksZ)] = ChunkSnapshot.EMPTY;
                }
            }
        }

        return new Snapshot(
            grid,
            minChunkX,
            minChunkZ,
            chunksX,
            chunksZ,
            heights,
            freeze(source.border()),
            copied,
            reused,
            bytes
        );
    }

    private int indexOf(final int chunkX, final int chunkZ, final int minChunkX, final int minChunkZ, final int chunksZ) {
        return (chunkX - minChunkX) * chunksZ + (chunkZ - minChunkZ);
    }

    /**
     * Drops entries that are older than the lifetime.
     *
     * <p>The insertion order of the map is the age order, so the walk stops at the first entry that
     * is still young.
     *
     * @param tick current tick
     */
    private void evictExpired(final long tick) {
        if (tick < this.lastTick) {
            // a restarted world or a test that rewound the clock: drop what cannot be described
            this.entries.clear();
        }
        this.lastTick = tick;
        final Iterator<Entry> iterator = this.entries.values().iterator();
        while (iterator.hasNext()) {
            final Entry entry = iterator.next();
            if (tick - entry.tick() <= SECTION_LIFETIME_TICKS) {
                return;
            }
            iterator.remove();
        }
    }

    /**
     * Copies the border numbers a snapshot answers with.
     *
     * <p>The copy is deliberate: a search that reads a border that shrinks underneath it would be
     * reading live state from a thread that does not own it. The live border is checked again when the
     * result is applied.
     *
     * @param border live border
     * @return a border that never moves
     */
    private static WorldBorder freeze(final WorldBorder border) {
        final WorldBorder frozen = new WorldBorder();
        frozen.setCenter(border.getCenterX(), border.getCenterZ());
        frozen.setSize(border.getSize());
        return frozen;
    }

    /**
     * One cached section.
     *
     * @param states block states, copied and never written again
     * @param tick   tick the copy was taken in
     * @param bytes  estimated size of the copy
     */
    private record Entry(PalettedContainer<BlockState> states, long tick, int bytes) {
    }

    /**
     * One chunk of a snapshot: sections by index, with {@code null} for the ones that are all air.
     *
     * @param sections section states, indexed from the bottom of the world
     */
    private record ChunkSnapshot(PalettedContainer<BlockState> @Nullable [] sections) {

        /**
         * A loaded chunk that holds nothing at all.
         */
        private static final ChunkSnapshot EMPTY = new ChunkSnapshot(null);

        @Nullable BlockState state(final int localX, final int blockY, final int localZ, final int sectionIndex) {
            if (this.sections == null) {
                return Blocks.AIR.defaultBlockState();
            }
            if (sectionIndex < 0 || sectionIndex >= this.sections.length) {
                return Blocks.AIR.defaultBlockState();
            }
            final @Nullable PalettedContainer<BlockState> states = this.sections[sectionIndex];
            return states == null ? Blocks.AIR.defaultBlockState() : states.get(localX, blockY & 15, localZ);
        }
    }

    /**
     * The sections one search may read, frozen.
     *
     * <p>Reads follow {@code PathNavigationRegion} exactly, because the search has to answer the same
     * question on both: a position outside the build height is air, a position in a chunk that was not
     * loaded is air for {@link #getBlockState} and {@code null} for {@link #getBlockStateIfLoaded}, and
     * an all-air section is air without a copy behind it.
     */
    public static final class Snapshot {

        private final ChunkSnapshot[] grid;
        private final int minChunkX;
        private final int minChunkZ;
        private final int chunksX;
        private final int chunksZ;
        private final LevelHeightAccessor heights;
        private final WorldBorder border;
        private final int sectionsCopied;
        private final int sectionsReused;
        private final long bytes;

        private Snapshot(
            final ChunkSnapshot[] grid,
            final int minChunkX,
            final int minChunkZ,
            final int chunksX,
            final int chunksZ,
            final LevelHeightAccessor heights,
            final WorldBorder border,
            final int sectionsCopied,
            final int sectionsReused,
            final long bytes
        ) {
            this.grid = grid;
            this.minChunkX = minChunkX;
            this.minChunkZ = minChunkZ;
            this.chunksX = chunksX;
            this.chunksZ = chunksZ;
            this.heights = heights;
            this.border = border;
            this.sectionsCopied = sectionsCopied;
            this.sectionsReused = sectionsReused;
            this.bytes = bytes;
        }

        /**
         * Returns the copy of a block state.
         *
         * @param x block x
         * @param y block y
         * @param z block z
         * @return the state, air when the position is outside the world or in an unloaded chunk
         */
        public BlockState getBlockState(final int x, final int y, final int z) {
            if (this.heights.isOutsideBuildHeight(y)) {
                return Blocks.AIR.defaultBlockState();
            }
            final @Nullable ChunkSnapshot chunk = this.chunk(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z));
            return chunk == null ? Blocks.AIR.defaultBlockState() : chunk.state(x & 15, y, z & 15, this.heights.getSectionIndex(y));
        }

        /**
         * Returns the copy of a block state, or {@code null} when the chunk was not loaded.
         *
         * @param x block x
         * @param y block y
         * @param z block z
         * @return the state, or {@code null} for an unloaded chunk
         */
        public @Nullable BlockState getBlockStateIfLoaded(final int x, final int y, final int z) {
            if (this.heights.isOutsideBuildHeight(y)) {
                return Blocks.AIR.defaultBlockState();
            }
            final @Nullable ChunkSnapshot chunk = this.chunk(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z));
            return chunk == null ? null : chunk.state(x & 15, y, z & 15, this.heights.getSectionIndex(y));
        }

        /**
         * Returns the fluid of a copied block state.
         *
         * @param x block x
         * @param y block y
         * @param z block z
         * @return the fluid state
         */
        public FluidState getFluidState(final int x, final int y, final int z) {
            if (this.heights.isOutsideBuildHeight(y)) {
                return Fluids.EMPTY.defaultFluidState();
            }
            final @Nullable ChunkSnapshot chunk = this.chunk(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z));
            return chunk == null ? Fluids.EMPTY.defaultFluidState() : chunk.state(x & 15, y, z & 15, this.heights.getSectionIndex(y)).getFluidState();
        }

        /**
         * Returns the fluid of a copied block state, or {@code null} when the chunk was not loaded.
         *
         * @param x block x
         * @param y block y
         * @param z block z
         * @return the fluid state, or {@code null} for an unloaded chunk
         */
        public @Nullable FluidState getFluidIfLoaded(final int x, final int y, final int z) {
            if (this.heights.isOutsideBuildHeight(y)) {
                return Fluids.EMPTY.defaultFluidState();
            }
            final @Nullable ChunkSnapshot chunk = this.chunk(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z));
            return chunk == null ? null : chunk.state(x & 15, y, z & 15, this.heights.getSectionIndex(y)).getFluidState();
        }

        /**
         * Returns the border as it was when the snapshot was taken.
         *
         * @return the frozen border
         */
        public WorldBorder border() {
            return this.border;
        }

        /**
         * Returns the lowest block of the world the snapshot was taken from.
         *
         * @return the minimum y
         */
        public int minY() {
            return this.heights.getMinY();
        }

        /**
         * Returns the height of the world the snapshot was taken from.
         *
         * @return the height in blocks
         */
        public int height() {
            return this.heights.getHeight();
        }

        /**
         * Returns how many sections this snapshot had to copy.
         *
         * @return the number of freshly copied sections
         */
        public int sectionsCopied() {
            return this.sectionsCopied;
        }

        /**
         * Returns how many sections this snapshot reused from the cache.
         *
         * @return the number of reused sections
         */
        public int sectionsReused() {
            return this.sectionsReused;
        }

        /**
         * Returns the estimated size of the sections this snapshot copied.
         *
         * @return the size in bytes
         */
        public long bytes() {
            return this.bytes;
        }

        private @Nullable ChunkSnapshot chunk(final int chunkX, final int chunkZ) {
            final int x = chunkX - this.minChunkX;
            final int z = chunkZ - this.minChunkZ;
            if (x < 0 || x >= this.chunksX || z < 0 || z >= this.chunksZ) {
                return null;
            }
            return this.grid[x * this.chunksZ + z];
        }
    }
}
