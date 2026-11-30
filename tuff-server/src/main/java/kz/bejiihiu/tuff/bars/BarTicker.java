package kz.bejiihiu.tuff.bars;

import org.bukkit.entity.Player;

/**
 * The seam that puts work on the thread that owns a player.
 *
 * <p>The service never calls {@code Player#getScheduler()} itself: it hands the player to this interface
 * and gets a task back. That is what makes the threading rule checkable instead of a comment - a test
 * implements this with a recorder and asserts that every read and every packet happened inside a task
 * registered for that player.
 *
 * <p>In production the implementation is the player's {@code EntityScheduler}, the only scheduler whose
 * tasks are guaranteed to run where the player's state may be touched.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public interface BarTicker {

    /**
     * Runs a task once, on the thread that owns the player, as soon as possible.
     *
     * @param player the player whose thread the task needs
     * @param task   the work to run
     */
    void run(Player player, Runnable task);

    /**
     * Runs a task on the player's thread every period.
     *
     * @param player      the player whose thread the task needs
     * @param periodTicks how often to run, in game ticks
     * @param task        the work to run; the first run is one tick after the call
     * @return a handle that cancels the repeat, never {@code null}
     */
    TickHandle repeat(Player player, long periodTicks, Runnable task);

    /**
     * A scheduled repeat that can be cancelled from any thread.
     */
    interface TickHandle {

        /**
         * Stops the repeat. Idempotent.
         */
        void cancel();
    }
}
