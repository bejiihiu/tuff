/**
 * Per player info bars: heap, the region's tps and mspt, the online count and the player's world.
 *
 * <p>A bar is a display preference of one player, not a server feature: every bar is available on
 * every server, and the default for a player who never asked for one is "nothing shown". The choice
 * survives a relogin, which is the one thing the reference implementation this package is ported from
 * deliberately did not do.
 *
 * <p>Threading is the reason this package exists in this shape. A player's bar task runs on that
 * player's {@code EntityScheduler}, so reading their location for the region tps and sending the
 * bossbar packet are both legal. The heap is the only metric that needs a sampler, and it lives on the
 * shared async scheduler: region threads only read its volatile snapshot. Nothing here creates a
 * thread, and nothing here reads a world from a thread that does not own it.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
@NullMarked
package kz.bejiihiu.tuff.bars;

import org.jspecify.annotations.NullMarked;
