package kz.bejiihiu.tuff.async.redstone;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * The redstone state of one ticking region: the read memo of the cascade that is running right now, and the
 * "already explained this" flag of the ownership rule.
 *
 * <p>One instance lives in {@link RegionizedWorldData}, next to {@code wireHandler} and {@code turbo}, which is
 * the only place region-local redstone state can live without inventing a new registry, a merge/split hook or a
 * lifetime that outlives a tick. This object is owned by the region thread; nothing in it is shared between
 * regions.
 *
 * <h2>The memo</h2>
 *
 * <p>{@link #beginCascade()} is called once per root neighbour cascade, before
 * {@code CollectingNeighborUpdater.runUpdates} runs its loop, and {@link #endCascade()} is called in that
 * method's {@code finally}. While the cascade runs {@link #readMemo} answers remembered reads and
 * {@link #rememberRead} stores a read that came from the chunk. Reads outside a cascade are not touched: the
 * caller asks {@link #of} for the state once, gets {@code null} and goes to the chunk as always.
 *
 * <p>Two rules make the memo correct:
 *
 * <ul>
 *   <li>Inside a cascade <em>this region's</em> world changes only through {@code Level.setBlock} and
 *       Alternate Current's direct section write, and both publish the new state through
 *       {@link #publishWrite}. A publish overwrites its key, so a read after a write sees the write. A read of
 *       another region's chunk is never remembered: {@link #rememberRead} checks ownership first, because that
 *       block can change on another thread while this cascade runs. That read stays the race it always was and
 *       the memo does not extend it.</li>
 *   <li>The memo either answers a state it stored after the last write to that position, or it answers
 *       nothing. At the entry cap it freezes and drops everything rather than refuse a write, so the map can
 *       never serve the state from before a write.</li>
 * </ul>
 *
 * <p>Nesting is tolerated: a cascade opened inside a cascade shares the same memo session, and only the outer
 * {@code endCascade} closes it. Today {@code runUpdates} cannot nest (the collector's count prevents it), so
 * this is a safety net, not a used path.
 *
 * <h2>The drop log</h2>
 *
 * <p>A neighbour update that targets another region is dropped without an exception, a return value or a log.
 * That is Folia's ownership model and it stays that way; what changes is that the first such drop in a region
 * says so, with the position and what was dropped. The flag is per region data instance and the line is rate
 * limited across the process, so a region that is split and re-created under churn cannot flood the log; the
 * counter keeps counting through all of it.
 */
public final class RedstoneRegionState {

    private static final Logger LOGGER = LogManager.getLogger("Tuff/Redstone");
    private static final long LOG_INTERVAL_NANOS = 60_000_000_000L;
    private static final AtomicLong LAST_LOG_NANOS = new AtomicLong(Long.MIN_VALUE);

    // test seam, same shape as the hopper park's ownership check: production is the real region check
    Ownership ownership = TickThread::isTickThreadFor;

    private final RedstoneCascadeMemo memo = new RedstoneCascadeMemo();
    private int cascadeDepth;
    private boolean crossRegionLogged;

    /**
     * Creates the empty state of a region.
     */
    public RedstoneRegionState() {
    }

    /**
     * Answers the redstone state of a region, or {@code null} when the caller has no region.
     *
     * @param  data region data of the level that is ticking, or {@code null} outside a region
     * @return      the state of that region, or {@code null}
     */
    public static @Nullable RedstoneRegionState of(final @Nullable RegionizedWorldData data) {
        return data == null ? null : data.tuffRedstone;
    }

    /**
     * Opens the read memo of a neighbour cascade. Called before the cascade loop, once per root update; a
     * nested call joins the session that is already open.
     */
    public void beginCascade() {
        if (this.cascadeDepth++ == 0) {
            this.memo.begin();
        }
    }

    /**
     * Closes the read memo and adds its reuse to the totals. Called from the cascade's {@code finally}, so it
     * runs even when a block throws; only the outer call closes the session.
     */
    public void endCascade() {
        if (this.cascadeDepth == 0) {
            return;
        }

        if (--this.cascadeDepth == 0) {
            this.memo.end();
            RedstoneMetrics.memoSession(this.memo.hits(), this.memo.misses());
        }
    }

    /**
     * Answers the memo of the cascade that is running, or {@code null} when no cascade is running.
     *
     * @return the active memo, or {@code null} outside a cascade
     */
    public @Nullable RedstoneCascadeMemo memo() {
        return this.cascadeDepth > 0 ? this.memo : null;
    }

    /**
     * Answers a remembered read. Returns {@code null} outside a cascade, on a miss and after the memo froze.
     *
     * @param  pos position that is about to be read
     * @return     the remembered state, or {@code null} when the caller has to read the chunk
     */
    public @Nullable BlockState readMemo(final BlockPos pos) {
        final RedstoneCascadeMemo active = this.memo();
        return active == null ? null : active.get(pos);
    }

    /**
     * Remembers a state that was read from the chunk, unless the position belongs to another region.
     *
     * <p>Only reads of this region's chunks enter the map. A foreign block can be written by its own region
     * thread at any moment, so remembering it would extend a race that already exists into the whole cascade.
     *
     * @param level level the position belongs to
     * @param pos   position that was read
     * @param state state the chunk answered with
     */
    public void rememberRead(final Level level, final BlockPos pos, final BlockState state) {
        final RedstoneCascadeMemo active = this.memo();
        if (active != null && this.ownership.test(level, pos)) {
            active.put(pos, state);
        }
    }

    /**
     * Publishes a state that was just written to this region's world, so a later read in the same cascade sees
     * it. The caller is the owning region; no ownership check is needed.
     *
     * @param pos   position that was written
     * @param state state now stored at the position
     */
    public void publishWrite(final BlockPos pos, final BlockState state) {
        final RedstoneCascadeMemo active = this.memo();
        if (active != null) {
            active.put(pos, state);
        }
    }

    /**
     * Publishes a state that was just written to this region's world, so a later read in the same cascade sees
     * it.
     *
     * <p>Called from {@code Level.setBlock} after a successful chunk write and from
     * {@code AlternateCurrent.LevelHelper.setWireState} after a direct section write. A write is always by the
     * owning region, so it is published without an ownership check; outside a cascade this is one null check.
     *
     * @param data  region data of the level that was written, or {@code null} outside a region
     * @param pos   position that was written
     * @param state state now stored at the position
     */
    public static void publishWrite(final @Nullable RegionizedWorldData data, final BlockPos pos, final BlockState state) {
        final @Nullable RedstoneRegionState region = of(data);
        if (region != null) {
            region.publishWrite(pos, state);
        }
    }

    /**
     * Explains the first cross-region drop of this region, and stays quiet afterwards.
     *
     * @param level level the update was about to touch
     * @param pos   position that belongs to another region
     * @param site  what was dropped
     */
    void noteCrossRegionDrop(final Level level, final BlockPos pos, final String site) {
        if (this.crossRegionLogged) {
            return;
        }

        this.crossRegionLogged = true;
        final long now = System.nanoTime();
        final long last = LAST_LOG_NANOS.get();
        if (last != Long.MIN_VALUE && now - last < LOG_INTERVAL_NANOS) {
            return;
        }
        if (!LAST_LOG_NANOS.compareAndSet(last, now)) {
            return;
        }

        LOGGER.warn(
            "Redstone {} at {} in {} targets a block outside the ticking region; the neighbour is not notified. "
                + "This is the first such drop in this region; the rest are counted, not logged.",
            site,
            pos.toShortString(),
            level.dimension().identifier()
        );
    }

    /**
     * Answers whether a position belongs to the region that is asking. Production is Folia's real check; tests
     * replace it, the same way the hopper park's ownership seam is replaced.
     */
    @FunctionalInterface
    interface Ownership {

        /**
         * Answers whether the position is owned by the region.
         *
         * @param  level level the position is in
         * @param  pos   position to check
         * @return       {@code true} when this region owns the position
         */
        boolean test(Level level, BlockPos pos);
    }
}
