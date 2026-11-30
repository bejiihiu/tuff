package kz.bejiihiu.tuff.async.gen;

import java.util.ArrayList;
import java.util.List;

/**
 * Renders the rental snapshot for {@code /tuff gen}.
 *
 * <p>Three lines, because an operator asks three questions in this order: is generation actually
 * renting, is it healthy while it does, and what did the shutdown-adjacent paths do. The first line
 * mirrors the accounting contract from the outside: rented bodies against the consumer limit, with
 * the queue depth and the fallback count right next to it.
 */
public final class ChunkGenReport {

    private ChunkGenReport() {
    }

    /**
     * Builds the report lines.
     *
     * @param stats snapshot to render
     * @return immutable lines, never empty
     */
    public static List<String> overview(final ChunkGenStats stats) {
        final List<String> lines = new ArrayList<>(3);
        lines.add("chunk generation: rented " + stats.active() + '/' + stats.limit()
            + " of compute (" + stats.queued() + " queued, " + stats.degraded() + " degraded)");
        lines.add("worlds: " + stats.worlds()
            + "  rented: " + stats.rented()
            + "  moonrise: " + stats.fallback()
            + "  refused: " + stats.rejected()
            + "  priority moves: " + stats.priorityMoves());
        lines.add("cancelled before start: " + stats.cancelledBeforeStart()
            + "  started after cancel: " + stats.startedAfterCancel()
            + (stats.rentsAnything()
                ? ""
                : "  (nothing rented yet: no generation stage has been submitted)"));
        return List.copyOf(lines);
    }
}
