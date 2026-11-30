package kz.bejiihiu.tuff.async.redstone;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * Block state reads remembered for the length of one neighbour cascade.
 *
 * <p>A redstone cascade is a burst of neighbour updates inside {@code CollectingNeighborUpdater.runUpdates}:
 * a lever flips, then forty-odd updates ask the same handful of positions what is there. A wire update alone
 * reads six to forty states through {@code Level.getBestNeighborSignal} and four to twelve through the wire
 * rule, and the next update in the same cascade asks most of the same positions again. The map below answers
 * those repeats without touching the chunk.
 *
 * <h2>Why this is safe</h2>
 *
 * <p>The memo only exists while a cascade exists. It is opened when {@code runUpdates} starts and closed in its
 * {@code finally}, so nothing is carried from one root update to the next, and there is no invalidation
 * surface to get wrong. Inside a cascade the world changes through exactly two doors: {@code Level.setBlock}
 * (including everything that funnels into it - {@code updateOrDestroy}, pistons, block removal) and
 * {@code AlternateCurrent}'s direct section write in {@code LevelHelper.setWireState}. Both publish the state
 * they just wrote through {@link RedstoneRegionState#publishWrite}, so a read after a write always sees the
 * write. A position that is read but never written is answered from the map; a position that is not in the map
 * is read once and then remembered.
 *
 * <p>Reads outside a cascade do not go through the memo at all: {@link RedstoneRegionState#memo()} answers
 * {@code null} and {@code Level.getBlockState} falls through to the chunk, which keeps the hot path of a ticking
 * server byte for byte what it was.
 *
 * <p>The map has a hard entry cap. A pathological machine can chain a million updates, and an unbounded read
 * cache would hold a million states for the rest of the tick. Past the cap reads still miss and still read the
 * chunk - the memo only stops paying, it never stops being correct.
 */
public final class RedstoneCascadeMemo {

    // past this many distinct positions the reuse is gone anyway, and the map must not grow with the cascade
    private static final int MAX_ENTRIES = 8192;

    private final Long2ObjectOpenHashMap<BlockState> reads = new Long2ObjectOpenHashMap<>(64);
    private long hits;
    private long misses;

    /**
     * Creates an inactive memo. Only {@link RedstoneRegionState} opens it.
     */
    RedstoneCascadeMemo() {
    }

    void begin() {
        // clear here as well as at the end: a cascade that died before its finally must not leak a single entry
        this.reads.clear();
        this.hits = 0L;
        this.misses = 0L;
    }

    void end() {
        this.reads.clear();
    }

    /**
     * Answers a remembered read, or records the miss so the caller reads the chunk.
     *
     * @param pos position that is about to be read
     * @return the state remembered for this cascade, or {@code null} when the position was not read yet
     */
    public @Nullable BlockState get(final BlockPos pos) {
        final BlockState cached = this.reads.get(pos.asLong());
        if (cached == null) {
            this.misses++;
            return null;
        }

        this.hits++;
        return cached;
    }

    /**
     * Remembers a read, or rather the state the caller just read from the chunk.
     *
     * @param pos   position that was read
     * @param state state the world answered with
     */
    public void put(final BlockPos pos, final BlockState state) {
        if (this.reads.size() < MAX_ENTRIES) {
            this.reads.put(pos.asLong(), state);
        }
    }

    long hits() {
        return this.hits;
    }

    long misses() {
        return this.misses;
    }
}
