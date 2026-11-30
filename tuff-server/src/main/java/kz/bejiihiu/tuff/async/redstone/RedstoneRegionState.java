package kz.bejiihiu.tuff.async.redstone;

import io.papermc.paper.threadedregions.RegionizedWorldData;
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
 * method's {@code finally}. While the cascade runs {@link #memo()} answers the memo and
 * {@code Level.getBlockState} remembers reads; outside it the answer is {@code null} and the chunk is read as
 * always. {@link #publishWrite} is the other half: every write that lands in the world during a cascade
 * ({@code Level.setBlock} and Alternate Current's direct section write) pushes the new state into the memo, so a
 * read that follows a write sees the write and never the state from before it.
 *
 * <p>There is deliberately no invalidation and no version counter. The memo cannot be stale because nothing
 * can change the world inside a cascade without going through one of the two publish points, and it cannot
 * outlive the cascade because the {@code finally} is the only way out of the loop.
 *
 * <h2>The drop log</h2>
 *
 * <p>A neighbour update that targets another region is dropped without an exception, a return value or a log.
 * That is Folia's ownership model and it stays that way; what changes is that the first such drop in a region
 * says so once, with the position and what was dropped, instead of never. The flag is per region data instance,
 * so a region that is split or merged explains itself again - which is what an operator wants after a topology
 * change.
 */
public final class RedstoneRegionState {

    private static final Logger LOGGER = LogManager.getLogger("Tuff/Redstone");

    private final RedstoneCascadeMemo memo = new RedstoneCascadeMemo();
    private boolean cascadeActive;
    private boolean crossRegionLogged;

    /**
     * Creates the empty state of a region.
     */
    public RedstoneRegionState() {
    }

    /**
     * Opens the read memo of a root neighbour cascade. Called before the cascade loop, once per root update.
     */
    public void beginCascade() {
        this.cascadeActive = true;
        this.memo.begin();
    }

    /**
     * Closes the read memo and adds its reuse to the totals. Called from the cascade's {@code finally}, so it
     * runs even when a block throws.
     */
    public void endCascade() {
        if (!this.cascadeActive) {
            return;
        }

        this.cascadeActive = false;
        this.memo.end();
        RedstoneMetrics.memoSession(this.memo.hits(), this.memo.misses());
    }

    /**
     * Answers the memo of the cascade that is running, or {@code null} when no cascade is running.
     *
     * @return the active memo, or {@code null} outside a cascade
     */
    public @Nullable RedstoneCascadeMemo memo() {
        return this.cascadeActive ? this.memo : null;
    }

    /**
     * Publishes a state that was just written to the world, so a later read in the same cascade sees it.
     *
     * <p>Called from {@code Level.setBlock} after a successful chunk write and from
     * {@code AlternateCurrent.LevelHelper.setWireState} after a direct section write. Outside a cascade this is
     * one null check.
     *
     * @param level level the write landed in
     * @param pos   position that was written
     * @param state state now stored at the position
     */
    public static void publishWrite(final Level level, final BlockPos pos, final BlockState state) {
        final RegionizedWorldData data = level.getCurrentWorldData();
        if (data == null) {
            return;
        }

        final @Nullable RedstoneCascadeMemo active = data.tuffRedstone.memo();
        if (active != null) {
            active.put(pos, state);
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
        LOGGER.warn(
            "Redstone {} at {} in {} targets a block outside the ticking region; the neighbour is not notified. "
                + "This is the first such drop in this region; the rest are counted, not logged.",
            site,
            pos.toShortString(),
            level.dimension().identifier()
        );
    }
}
