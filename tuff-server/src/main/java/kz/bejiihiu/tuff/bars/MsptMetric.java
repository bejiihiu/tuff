package kz.bejiihiu.tuff.bars;

import java.util.Map;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

/**
 * Milliseconds per tick of the player's region.
 *
 * <p>What is measured, exactly, because the number is easy to fake:
 *
 * <p>First choice is {@code Server#getAverageTickTime} on the player's own region thread. On Folia that
 * call is region scoped - it reports the current region's five second tick report and throws
 * {@code UnsupportedOperationException} anywhere else - so it is the same report the region tps array is
 * built from, in milliseconds instead of ticks per second. It is not a sampler of our own task and it
 * cannot be: there is no per tick hook for a server to hang one on. A healthy region therefore reads a
 * few milliseconds, not fifty.
 *
 * <p>Second choice, when the report is absent or still empty (a region younger than its first window),
 * is derived from the region tps: a tick is {@code 1000 / tps} milliseconds, so twenty tps is the fifty
 * millisecond budget and ten tps is a hundred. That number is honest about being a floor - a healthy
 * region is drawn at the budget whatever its real tick cost, because the tps window cannot tell a two
 * millisecond tick from a fifty millisecond one - so it is drawn with a tilde and never replaces the
 * measured value.
 *
 * <p>What is deliberately not done: a repeating task on each region that measures the gap between its
 * own runs. That measures how late our task was scheduled, which is a pacing signal, and it would be
 * presented as cpu time. The measured report above is strictly better and costs one call.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class MsptMetric implements BarMetric {

    private static final double TICK_BUDGET_MILLIS = 50.0d;

    private static final int CHUNK_SHIFT = 4;

    private static final String DERIVED_MARK = "~";

    private final HealthThresholds thresholds;
    private final TpsWindow window;
    private final String badge;

    /**
     * Creates the metric.
     *
     * @param thresholds where the good and middle bands end, in milliseconds
     * @param window     the region tps window the derived fallback reads
     * @param badge      the unit shown after the number, for example {@code ms}
     */
    public MsptMetric(final HealthThresholds thresholds, final TpsWindow window, final String badge) {
        this.thresholds = thresholds;
        this.window = window;
        this.badge = badge;
    }

    @Override
    public BarId bar() {
        return BarId.MSPT;
    }

    @Override
    public BarReading read(final Player player) {
        final @Nullable Double measured = measuredMillis(player);
        if (measured != null) {
            return this.measuredReading(measured);
        }
        final World world = player.getWorld();
        final Location location = player.getLocation();
        final double @Nullable [] region = player.getServer().getRegionTPS(
            world, location.getBlockX() >> CHUNK_SHIFT, location.getBlockZ() >> CHUNK_SHIFT);
        return this.derivedReading(TpsWindow.at(region, this.window));
    }

    /**
     * Reads the region scoped tick report, if this thread is on a region at all.
     *
     * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore): the trick of asking
     * {@code getAverageTickTime} from the player's own task, so the "not on any region" refusal never
     * fires, is theirs.
     *
     * @param player the player whose region is being read
     * @return the average tick time in milliseconds, or {@code null} when there is no usable report
     */
    private static @Nullable Double measuredMillis(final Player player) {
        try {
            final double millis = player.getServer().getAverageTickTime();
            return Double.isFinite(millis) && millis > 0.0d ? millis : null;
        } catch (RuntimeException _) {
            // "Not on any region" is the documented refusal; a bar has nothing to add to it
            return null;
        }
    }

    /**
     * Turns a measured tick time into a reading.
     *
     * @param millis the region's average tick time
     * @return the reading, never {@code null}
     */
    public BarReading measuredReading(final double millis) {
        final double value = Math.max(0.0d, millis);
        return new BarReading(
            Math.clamp(value / TICK_BUDGET_MILLIS, 0.0d, 1.0d),
            this.thresholds.health(value),
            Map.of("mspt", BarFormats.millis(value), "badge", this.badge)
        );
    }

    /**
     * Turns a region tps into the derived tick time.
     *
     * @param tps the region tps, or {@code null} when the region is gone
     * @return the reading with a tilde on the number, or a dashed reading without a tps
     */
    public BarReading derivedReading(final @Nullable Double tps) {
        if (tps == null || !Double.isFinite(tps) || tps <= 0.0d) {
            return BarReading.unknown(Map.of("mspt", BarFormats.UNKNOWN, "badge", this.badge));
        }
        final double value = 1000.0d / tps;
        return new BarReading(
            Math.clamp(value / TICK_BUDGET_MILLIS, 0.0d, 1.0d),
            this.thresholds.health(value),
            Map.of("mspt", DERIVED_MARK + BarFormats.millis(value), "badge", this.badge)
        );
    }
}
