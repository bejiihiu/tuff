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
 * <p>The memo only exists while a cascade exists, and only for positions this region owns. It is opened when
 * {@code runUpdates} starts and closed in its {@code finally}, so nothing is carried from one root update to
 * the next. Inside a cascade this region's world changes through two doors: {@code Level.setBlock} (including
 * everything that funnels into it - {@code updateOrDestroy}, pistons, block removal) and Alternate Current's
 * direct section write in {@code LevelHelper.setWireState}. Both publish the state they just wrote through
 * {@link RedstoneRegionState#publishWrite}, and a write always updates its key, so a read after a write sees
 * the write.
 *
 * <p>A read of another region's chunk is never remembered ({@link RedstoneRegionState#rememberRead} asks the
 * ownership check first), because that block can change on another thread at any moment. Those reads keep the
 * race they always had and are not extended by this map.
 *
 * <h2>The cap</h2>
 *
 * <p>Remembering stops after 8192 distinct positions. The rule is not "ignore inserts past the cap": that would
 * break the publish contract, because a write to a position that is already in the map must still be visible
 * to the next read. Instead the memo <em>freezes</em> when a new position would cross the cap: it drops
 * everything it remembered and answers nothing for the rest of that cascade, so every subsequent read goes to
 * the chunk. A wrong answer is impossible - the map is either up to date, or empty of answers. The cost is
 * only reuse on cascades that touch more than 8192 distinct positions.
 */
public final class RedstoneCascadeMemo {

    // past this many distinct positions the reuse is gone anyway, and the map must not grow with the cascade
    private static final int MAX_ENTRIES = 8192;

    private final Long2ObjectOpenHashMap<BlockState> reads = new Long2ObjectOpenHashMap<>();
    private boolean frozen;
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
        this.frozen = false;
        this.hits = 0L;
        this.misses = 0L;
    }

    void end() {
        this.reads.clear();
        this.frozen = false;
    }

    /**
     * Answers a remembered read, or records the miss so the caller reads the chunk.
     *
     * @param  pos position that is about to be read
     * @return     the state remembered for this cascade, or {@code null} when the position was not read yet or
     *             the memo is frozen
     */
    public @Nullable BlockState get(final BlockPos pos) {
        if (this.frozen) {
            this.misses++;
            return null;
        }

        final BlockState cached = this.reads.get(pos.asLong());
        if (cached == null) {
            this.misses++;
            return null;
        }

        this.hits++;
        return cached;
    }

    /**
     * Publishes a state: remembers a read, or overwrites the entry of a position that changed.
     *
     * <p>An existing key is always overwritten, even at the cap, because dropping that write would make the
     * next read of the same position return the state from before the write. A new key at the cap freezes the
     * memo instead; from then on every read misses and goes to the chunk.
     *
     * @param pos   position that was read or written
     * @param state state now stored there
     */
    public void put(final BlockPos pos, final BlockState state) {
        if (this.frozen) {
            return;
        }

        final long key = pos.asLong();
        if (this.reads.containsKey(key) || this.reads.size() < MAX_ENTRIES) {
            this.reads.put(key, state);
            return;
        }

        // a new key would cross the cap: drop what we have and stop answering, never answer a stale state
        this.frozen = true;
        this.reads.clear();
    }

    /**
     * Whether the memo has stopped remembering because the cascade outgrew the cap.
     *
     * @return {@code true} when every read now goes to the chunk
     */
    public boolean frozen() {
        return this.frozen;
    }

    long hits() {
        return this.hits;
    }

    long misses() {
        return this.misses;
    }
}
