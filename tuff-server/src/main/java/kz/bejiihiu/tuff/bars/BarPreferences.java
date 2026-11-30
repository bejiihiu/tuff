package kz.bejiihiu.tuff.bars;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Which bar each player chose. Pure state: no Bukkit, no IO.
 *
 * <p>One bar per player, not one per surface. A player holds at most one bar at a time, so turning on a
 * second one displaces the first - the same rule Purpur has, and the only one that makes sense when the
 * bossbar is a single resource and the actionbar is a single line.
 *
 * <p>Every mutator is atomic: commands land on arbitrary region threads while the reconcile loop and the
 * player's own task are reading the answer.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore). The original keyed the map by
 * surface as well; this server ships one bar per player, so the surface is derived from the bar.
 */
public final class BarPreferences {

    private final Object lock = new Object();
    private final Map<UUID, BarId> active;

    /**
     * Creates the state, usually from what the store read at startup.
     *
     * @param initial the stored choices, or an empty map
     */
    public BarPreferences(final Map<UUID, BarId> initial) {
        this.active = new LinkedHashMap<>(initial);
    }

    /**
     * Returns the bar a player chose.
     *
     * @param uuid the player
     * @return the bar, or {@code null} when they chose none
     */
    public @Nullable BarId active(final UUID uuid) {
        synchronized (this.lock) {
            return this.active.get(uuid);
        }
    }

    /**
     * Turns a bar on, displacing whatever the player had.
     *
     * @param uuid the player
     * @param bar  the bar to show
     * @return {@code true} when the choice changed
     */
    public boolean enable(final UUID uuid, final BarId bar) {
        synchronized (this.lock) {
            return this.active.put(uuid, bar) != bar;
        }
    }

    /**
     * Turns a bar off, but only when it is the one the player has.
     *
     * @param uuid the player
     * @param bar  the bar to hide
     * @return {@code true} when the choice changed
     */
    public boolean disable(final UUID uuid, final BarId bar) {
        synchronized (this.lock) {
            if (this.active.get(uuid) != bar) {
                return false;
            }
            this.active.remove(uuid);
            return true;
        }
    }

    /**
     * Flips a bar.
     *
     * @param uuid the player
     * @param bar  the bar to flip
     * @return the new state: {@code true} when the bar is now on
     */
    public boolean toggle(final UUID uuid, final BarId bar) {
        synchronized (this.lock) {
            if (this.active.get(uuid) == bar) {
                this.disable(uuid, bar);
                return false;
            }
            this.enable(uuid, bar);
            return true;
        }
    }

    /**
     * Forgets every choice of one player.
     *
     * @param uuid the player
     */
    public void clear(final UUID uuid) {
        synchronized (this.lock) {
            this.active.remove(uuid);
        }
    }

    /**
     * Returns a copy of the choices, json friendly in {@link BarStore}.
     *
     * @return player to bar, in insertion order
     */
    public Map<UUID, BarId> snapshot() {
        synchronized (this.lock) {
            return Map.copyOf(this.active);
        }
    }
}
