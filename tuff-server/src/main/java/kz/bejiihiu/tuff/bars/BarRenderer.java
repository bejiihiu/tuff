package kz.bejiihiu.tuff.bars;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

/**
 * Draws a bar onto one player's screen.
 *
 * <p>One bossbar instance per player is reused for whichever bar is live, so switching ram to tps
 * renames the same bar instead of stacking a second one on top of the first. Nothing here is shared
 * between players: a bossbar is per player Adventure state, and a server wide instance would be a race
 * between two regions the moment two players are online.
 *
 * <p>Every method that takes a player must be called on the thread that owns them - the bar service
 * reaches this class only through the player's task. {@link #forget} is the exception on purpose: a quit
 * has no safe thread left, so it drops the instance without touching the player.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class BarRenderer {

    private static final BossBar.Overlay OVERLAY = BossBar.Overlay.NOTCHED_20;

    private final Map<UUID, BossBar> bossBars = new ConcurrentHashMap<>();

    /**
     * Draws one reading, on the surface the bar belongs to.
     *
     * @param player  the player to draw for, on their owning thread
     * @param bar     which bar is live
     * @param reading the sampled values
     */
    public void render(final Player player, final BarId bar, final BarReading reading) {
        final Component line = BarStyle.line(bar, reading, bar.surface());
        if (bar.surface() == BarSurface.ACTIONBAR) {
            // a bossbar left over from a previous bar would sit there forever
            this.drop(player);
            player.sendActionBar(line);
            return;
        }
        final float progress = BarStyle.progress(reading);
        final BossBar.Color colour = BarStyle.bossBarColour(reading.health());
        final BossBar bossBar = this.bossBars.computeIfAbsent(
            player.getUniqueId(),
            uuid -> BossBar.bossBar(line, progress, colour, OVERLAY)
        );
        bossBar.name(line);
        bossBar.progress(progress);
        bossBar.color(colour);
        player.showBossBar(bossBar);
    }

    /**
     * Hides the bossbar this player has, if any.
     *
     * @param player the player to clear, on their owning thread
     */
    public void clear(final Player player) {
        this.drop(player);
    }

    /**
     * Drops the instance without touching the player.
     *
     * @param uuid the player who left
     */
    public void forget(final UUID uuid) {
        this.bossBars.remove(uuid);
    }

    /**
     * Returns the bar this player currently holds, for reports and for a test.
     *
     * @param uuid the player to ask about
     * @return the live instance, or {@code null}
     */
    public @Nullable BossBar heldBy(final UUID uuid) {
        return this.bossBars.get(uuid);
    }

    private void drop(final Player player) {
        final @Nullable BossBar bossBar = this.bossBars.remove(player.getUniqueId());
        if (bossBar != null) {
            player.hideBossBar(bossBar);
        }
    }
}
