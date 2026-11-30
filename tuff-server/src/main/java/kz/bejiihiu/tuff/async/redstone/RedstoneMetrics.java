package kz.bejiihiu.tuff.async.redstone;

import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/**
 * Counters of the redstone path: neighbour cascades, the work they did, what the region refused to update,
 * the physics events that were not built, and how much the one-cascade read memo reused.
 *
 * <p>Written from region threads, read from the command thread, so every counter is an adder. Nothing here
 * decides anything: a counter on a branch is the only trace of a drop that used to be silent.
 *
 * <p>The numbers answer four questions an operator asks when redstone misbehaves at a region border:
 *
 * <ul>
 *   <li>how many cascades the server runs and how many entries their queues were offered ({@link #cascades},
 *       {@link #updates}; the number is attempts, not accepted entries - the collector counts an update before
 *       the chained-update limit can refuse it, and a multi update counts once although it expands to six
 *       directions);</li>
 *   <li>how many updates were refused because the target belongs to another region, and how many because the
 *       target chunk could not answer ({@link #crossRegionDrops}, {@link #unloadedDrops}); the second bucket is
 *       collective - "the chunk is not there", "it is not loaded to full status" and "the state read came back
 *       empty" all land in it;</li>
 *   <li>how many {@code BlockPhysicsEvent} objects were not built because no plugin listens
 *       ({@link #physicsEventsSkipped});</li>
 *   <li>whether the read memo inside a cascade is actually used ({@link #memoHits}, {@link #memoMisses}).</li>
 * </ul>
 *
 * <p>All of them accumulate from server start; nothing resets them on a tick boundary or on a reload.
 */
public final class RedstoneMetrics {

    private static final RedstoneMetrics INSTANCE = new RedstoneMetrics();

    private final LongAdder cascades = new LongAdder();
    private final LongAdder updates = new LongAdder();
    private final LongAdder crossRegionDrops = new LongAdder();
    private final LongAdder unloadedDrops = new LongAdder();
    private final LongAdder physicsEventsSkipped = new LongAdder();
    private final LongAdder memoHits = new LongAdder();
    private final LongAdder memoMisses = new LongAdder();

    private RedstoneMetrics() {
    }

    /**
     * Records one root neighbour cascade and the number of entries its queue was offered.
     *
     * <p>This is an attempt count: the collector increments its counter before the chained-update limit can
     * refuse an entry, so the number is never lower than what was queued. A multi update counts once, even
     * though it expands to six directions.
     *
     * @param updates update attempts the cascade made, including the ones it dropped or refused
     */
    public static void cascade(final int updates) {
        INSTANCE.cascades.increment();
        if (updates > 0) {
            INSTANCE.updates.add(updates);
        }
    }

    /**
     * Records a neighbour or shape update refused because the target is outside the ticking region.
     *
     * <p>This is the drop that used to be silent and that changes behaviour at a border: the block is not
     * notified at all. The first one in a region logs, with the position; the log line itself is limited to one
     * per minute across the process, so a region that is split and re-created under churn cannot flood it. The
     * counter keeps counting through all of it.
     *
     * @param level level the update was about to touch
     * @param pos   position that belongs to another region
     * @param site  what was dropped, for the log line
     */
    public static void crossRegionDrop(final Level level, final BlockPos pos, final String site) {
        INSTANCE.crossRegionDrops.increment();
        final RegionizedWorldData data = level.getCurrentWorldData();
        if (data != null) {
            data.tuffRedstone.noteCrossRegionDrop(level, pos, site);
        }
    }

    /**
     * Records a neighbour or shape update skipped because the target chunk is not loaded.
     *
     * <p>Unlike the cross-region drop this is routine - unloaded chunks come and go all the time - so it is
     * counted and not logged.
     */
    public static void unloadedDrop() {
        INSTANCE.unloadedDrops.increment();
    }

    /**
     * Records one {@code BlockPhysicsEvent} that was not built because no plugin listens for it.
     */
    public static void physicsEventSkipped() {
        INSTANCE.physicsEventsSkipped.increment();
    }

    /**
     * Adds the reuse of one cascade to the totals. Called once when the cascade ends, so the hot read path
     * only pays a plain field increment.
     *
     * @param hits   reads answered from the memo during the cascade
     * @param misses reads that had to go to the chunk
     */
    public static void memoSession(final long hits, final long misses) {
        if (hits > 0L) {
            INSTANCE.memoHits.add(hits);
        }
        if (misses > 0L) {
            INSTANCE.memoMisses.add(misses);
        }
    }

    /**
     * Reads the counters.
     *
     * @return one snapshot for the report
     */
    static Snapshot snapshot() {
        return new Snapshot(
            INSTANCE.cascades.sum(),
            INSTANCE.updates.sum(),
            INSTANCE.crossRegionDrops.sum(),
            INSTANCE.unloadedDrops.sum(),
            INSTANCE.physicsEventsSkipped.sum(),
            INSTANCE.memoHits.sum(),
            INSTANCE.memoMisses.sum()
        );
    }

    /**
     * Renders the line {@code /tuff compute} prints for this path.
     *
     * @return the report line
     */
    public static List<String> reportLines() {
        return snapshot().lines();
    }

    /**
     * One reading of the counters.
     *
     * @param cascades             root neighbour cascades observed
     * @param updates              entries those cascades queued
     * @param crossRegionDrops     updates refused because the target is another region's
     * @param unloadedDrops        updates skipped because the target chunk is not loaded
     * @param physicsEventsSkipped physics events that were not built because nobody listens
     * @param memoHits             block reads answered from the one-cascade memo
     * @param memoMisses           block reads that had to go to the chunk
     */
    public record Snapshot(
        long cascades,
        long updates,
        long crossRegionDrops,
        long unloadedDrops,
        long physicsEventsSkipped,
        long memoHits,
        long memoMisses
    ) {

        /**
         * Renders the report line.
         *
         * @return the report line
         */
        public List<String> lines() {
            return List.of(String.format(
                Locale.ROOT,
                "  redstone: %d cascade(s), %d update attempt(s), %d cross-region drop(s), %d unloaded drop(s), "
                    + "%d physics event(s) skipped, cascade memo %d hit(s) / %d miss(es)",
                this.cascades,
                this.updates,
                this.crossRegionDrops,
                this.unloadedDrops,
                this.physicsEventsSkipped,
                this.memoHits,
                this.memoMisses
            ));
        }
    }
}
