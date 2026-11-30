package kz.bejiihiu.tuff.bars;

import java.util.Map;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

/**
 * The tps of the region the player is standing in.
 *
 * <p>Folia has no server wide tps, so a bar that says "tps" without saying where is lying. The value is
 * read with {@code Server#getRegionTPS}, which is thread safe, but the call is made from the player's
 * own task because that is the thread that owns their location. The chunk pair goes into the line, so
 * two players in different regions can tell why their numbers differ.
 *
 * <p>{@code getRegionTPS} answers {@code null} when no region owns the chunk - during a split, or for
 * a chunk that is not loaded - and the bar then shows a dash instead of guessing. There is no fallback
 * to the server wide array on purpose: on Folia that array is the current region's array, so it would
 * only repeat the answer we already have.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class TpsMetric implements BarMetric {

    private static final double MAX_TPS = 20.0d;

    private static final int CHUNK_SHIFT = 4;

    private final HealthThresholds thresholds;
    private final TpsWindow window;

    /**
     * Creates the metric.
     *
     * @param thresholds where the good and middle bands end, in tps
     * @param window     the window of the region report to show
     */
    public TpsMetric(final HealthThresholds thresholds, final TpsWindow window) {
        this.thresholds = thresholds;
        this.window = window;
    }

    @Override
    public BarId bar() {
        return BarId.TPS;
    }

    @Override
    public BarReading read(final Player player) {
        final World world = player.getWorld();
        final Location location = player.getLocation();
        final int chunkX = location.getBlockX() >> CHUNK_SHIFT;
        final int chunkZ = location.getBlockZ() >> CHUNK_SHIFT;
        return this.readingOf(player.getServer().getRegionTPS(world, chunkX, chunkZ), chunkX, chunkZ);
    }

    /**
     * Turns a reported region array into a reading.
     *
     * @param reported the five element array, or {@code null} when no region owns the chunk
     * @param chunkX   the chunk the player stands in, for the line
     * @param chunkZ   the chunk the player stands in, for the line
     * @return the reading, never {@code null}
     */
    public BarReading readingOf(final double @Nullable [] reported, final int chunkX, final int chunkZ) {
        final @Nullable Double raw = TpsWindow.at(reported, this.window);
        final @Nullable Double value = raw != null && Double.isFinite(raw) && raw > 0.0d ? raw : null;
        if (value == null) {
            return BarReading.unknown(Map.of(
                "tps", BarFormats.UNKNOWN,
                "region", BarFormats.UNKNOWN,
                "window", this.window.key()
            ));
        }
        return new BarReading(
            Math.clamp(value / MAX_TPS, 0.0d, 1.0d),
            this.thresholds.health(value),
            Map.of(
                "tps", BarFormats.tps(value),
                "region", chunkX + "," + chunkZ,
                "window", this.window.key()
            )
        );
    }
}
