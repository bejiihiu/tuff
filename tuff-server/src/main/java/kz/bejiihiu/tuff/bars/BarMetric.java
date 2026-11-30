package kz.bejiihiu.tuff.bars;

import org.bukkit.entity.Player;

/**
 * One source of a bar value.
 *
 * <p>A metric reads a player, because every bar is about where that player is: their region's tps,
 * their region's tick time, their world. The contract is therefore one and the same for all of them -
 * {@link #read} runs on the thread that owns the player, so it may touch their location and their
 * world, and it may not be called from anywhere else. The heap metric is the one exception in cost,
 * not in contract: it reads a volatile snapshot that a sampler keeps fresh.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public interface BarMetric {

    /**
     * Returns which bar this metric feeds.
     *
     * @return the bar this metric answers for
     */
    BarId bar();

    /**
     * Samples the value for one player.
     *
     * @param player the player whose bar is being drawn; the caller runs on their owning thread
     * @return the reading, never {@code null}
     */
    BarReading read(Player player);
}
