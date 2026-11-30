package kz.bejiihiu.tuff.bars;

import java.util.Map;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

/**
 * The player's world, its clock, the weather and their coordinates.
 *
 * <p>Every read happens inside the player's own task, which runs on the thread that owns the player and
 * therefore the region they stand in. Folia's clock and weather are world state rather than region
 * state, but reading them from the tick thread that owns the player is the safe side of that line:
 * nothing here touches a world from a command thread or a network thread.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class WorldMetric implements BarMetric {

    private static final long DAY_TICKS = 24_000L;

    @Override
    public BarId bar() {
        return BarId.WORLD;
    }

    @Override
    public BarReading read(final Player player) {
        final World world = player.getWorld();
        final Location location = player.getLocation();
        return this.readingOf(
            world.getName(),
            world.getTime(),
            world.hasStorm(),
            world.isThundering(),
            location.getBlockX(),
            location.getBlockY(),
            location.getBlockZ()
        );
    }

    /**
     * Turns world state into a reading without touching a live world.
     *
     * @param worldName  the world's name
     * @param ticks      the world time
     * @param storm      whether it rains
     * @param thundering whether it also thunders
     * @param blockX     the player's block x
     * @param blockY     the player's block y
     * @param blockZ     the player's block z
     * @return the reading, never {@code null}
     */
    public BarReading readingOf(
        final String worldName,
        final long ticks,
        final boolean storm,
        final boolean thundering,
        final int blockX,
        final int blockY,
        final int blockZ
    ) {
        final long cycle = Math.floorMod(ticks, DAY_TICKS);
        return new BarReading(
            (double) cycle / DAY_TICKS,
            BarHealth.UNKNOWN,
            Map.of(
                "world", worldName,
                "time", BarFormats.clock(ticks),
                "cycle", BarFormats.dayPercent(ticks),
                "weather", weatherWord(storm, thundering),
                "coords", blockX + ", " + blockY + ", " + blockZ
            )
        );
    }

    private static String weatherWord(final boolean storm, final boolean thundering) {
        if (thundering) {
            return "thunder";
        }
        return storm ? "rain" : "clear";
    }
}
