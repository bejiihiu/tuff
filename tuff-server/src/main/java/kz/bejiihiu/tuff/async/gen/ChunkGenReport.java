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
            + refusalNote(stats));
        return List.copyOf(lines);
    }

    /**
     * Explains why the rental line shows no rented body, without guessing the cause.
     *
     * <p>"Nothing was submitted" and "every submission was refused" look identical in the rented
     * counter, and they mean different things to an operator: the first is a server that has not
     * generated anything yet, the second is a rental that is not taking the work it was offered.
     *
     * @param stats snapshot to explain
     * @return the suffix of the third line, empty when work is renting
     */
    private static String refusalNote(final ChunkGenStats stats) {
        if (stats.rentsAnything()) {
            return "";
        }
        if (stats.rejected() > 0L) {
            return "  (" + stats.rejected() + " submission(s) refused, those stages went to Moonrise)";
        }
        if (stats.degraded() > 0L) {
            return "  (no stage is renting: " + stats.degraded()
                + " task(s) came back from the engine to Moonrise)";
        }
        if (stats.fallback() > 0L) {
            return "  (no stage is renting: every stage so far stays on Moonrise)";
        }
        return "  (nothing rented yet: no generation stage has been submitted)";
    }
}
