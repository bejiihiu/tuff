package kz.bejiihiu.tuff.bars;

import java.util.Map;
import org.bukkit.entity.Player;

/**
 * Online players against the slot limit.
 *
 * <p>Both numbers are plain server counters, so any thread may read them. The bar carries no health
 * meaning on purpose: a full server is not "bad" and an empty one is not "good", so the fill is the
 * occupancy and the mark stays neutral.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class PlayersMetric implements BarMetric {

    @Override
    public BarId bar() {
        return BarId.PLAYERS;
    }

    @Override
    public BarReading read(final Player player) {
        return this.readingOf(player.getServer().getOnlinePlayers().size(), player.getServer().getMaxPlayers());
    }

    /**
     * Turns a count into a reading.
     *
     * <p>A lowered slot limit can leave the real count above the maximum; the real number is shown and
     * the fill stays inside the bar.
     *
     * @param online players connected right now
     * @param max    configured slots
     * @return the reading, never {@code null}
     */
    public BarReading readingOf(final int online, final int max) {
        final int slots = Math.max(0, max);
        final int players = Math.max(0, online);
        final Double fraction = slots > 0 ? Math.clamp((double) players / slots, 0.0d, 1.0d) : null;
        return new BarReading(
            fraction == null ? 0.0d : fraction,
            BarHealth.UNKNOWN,
            Map.of(
                "online", Integer.toString(players),
                "max", Integer.toString(slots),
                "pct", fraction == null ? BarFormats.UNKNOWN : BarFormats.percent(fraction)
            )
        );
    }
}
