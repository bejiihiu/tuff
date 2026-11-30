package kz.bejiihiu.tuff.bars;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

/**
 * The production {@link BarTicker}: the player's own {@code EntityScheduler}.
 *
 * <p>Folia has no main thread, so "run this where that player's state is legal to touch" is exactly the
 * entity scheduler, and the task is dropped by the server when the entity retires - which is what a quit
 * racing a render wants.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class PlayerBarTicker implements BarTicker {

    private final Plugin plugin;

    /**
     * Creates the ticker.
     *
     * @param plugin the task owner the entity scheduler insists on
     */
    public PlayerBarTicker(final Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void run(final Player player, final Runnable task) {
        // a retired player drops the task; there is nothing to do about a player who left mid-command
        player.getScheduler().run(this.plugin, scheduled -> task.run(), null);
    }

    @Override
    public TickHandle repeat(final Player player, final long periodTicks, final Runnable task) {
        final @Nullable ScheduledTask scheduled =
            player.getScheduler().runAtFixedRate(this.plugin, ignored -> task.run(), null, 1L, Math.max(1L, periodTicks));
        if (scheduled == null) {
            // the player retired before the first run: there is nothing to cancel
            return () -> { };
        }
        return scheduled::cancel;
    }
}
