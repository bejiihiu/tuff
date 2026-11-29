package kz.bejiihiu.tuff.async.paths;

import java.util.List;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate of the pathfinding report: an operator reads it, so the numbers have to be the ones the path
 * counted, and the reasons have to add up to the inline total.
 */
@AllFeatures
@DisplayName("pathfinding metrics")
class PathfindingMetricsTest {

    @Test
    @DisplayName("the report separates accepted work, dropped work and inline reasons")
    void theReportAddsUp() {
        final PathfindingMetrics metrics = new PathfindingMetrics();
        metrics.submit();
        metrics.submit();
        metrics.apply(2_000_000L);
        metrics.dedup();
        metrics.staleDrop();
        metrics.inline(PathfindingMetrics.Reason.CROSS_REGION);
        metrics.inline(PathfindingMetrics.Reason.CROSS_REGION);
        metrics.inline(PathfindingMetrics.Reason.OVERSIZE);
        metrics.captured(500_000L, 3, 7, 4096L);
        metrics.searched(100_000L);
        metrics.searched(300_000L);

        final PathfindingMetrics.Snapshot snapshot = metrics.snapshot();
        assertEquals(2L, snapshot.submitted());
        assertEquals(1L, snapshot.applied());
        assertEquals(1L, snapshot.deduped());
        assertEquals(1L, snapshot.staleDrops());
        assertEquals(2L, snapshot.searches());
        assertEquals(3L, snapshot.sectionsCopied());
        assertEquals(7L, snapshot.sectionsReused());

        final List<String> lines = snapshot.lines();
        assertEquals(2, lines.size(), "the report is one block of two lines");
        assertTrue(lines.get(0).contains("2 submitted"), lines.get(0));
        assertTrue(lines.get(0).contains("3 inline (2 cross region, 1 oversize)"), lines.get(0));
        assertTrue(lines.get(1).contains("p50 0.100 ms"), lines.get(1));
        assertTrue(lines.get(1).contains("p95 0.300 ms"), lines.get(1));
        assertTrue(lines.get(1).contains("500 us capturing"), lines.get(1));
        assertTrue(lines.get(1).contains("2000 us applying"), lines.get(1));
        assertTrue(lines.get(1).contains("4 KiB captured"), lines.get(1));
    }

    @Test
    @DisplayName("an untouched path reports zeroes, not nulls")
    void anEmptyReportIsReadable() {
        final List<String> lines = new PathfindingMetrics().snapshot().lines();
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).contains("0 submitted"), lines.get(0));
        assertTrue(lines.get(0).contains("(none)"), lines.get(0));
        assertTrue(lines.get(1).contains("p50 0.000 ms"), lines.get(1));
    }
}
