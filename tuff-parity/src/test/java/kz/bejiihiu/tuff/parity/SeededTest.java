package kz.bejiihiu.tuff.parity;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The generator has to be reproducible from the seed alone, and a forked case has to be independent of
 * how many cases were generated before it.
 */
class SeededTest {

    @Test
    void theSameSeedProducesTheSameCases() {
        final List<Integer> first = draw(Seeded.of(20261129L));
        final List<Integer> second = draw(Seeded.of(20261129L));
        assertEquals(first, second);

        final List<Integer> other = draw(Seeded.of(20261130L));
        assertNotEquals(first, other, "a different seed must produce different inputs");
    }

    @Test
    void aForkedCaseDoesNotDependOnTheCasesBeforeIt() {
        final Seeded run = Seeded.of(4711L);
        for (int index = 0; index < 5; index++) {
            // advancing the base stream must not move a forked case
            run.nextInt(1_000);
        }
        final int caseIndex = 3;
        final List<Integer> late = draw(run.fork(caseIndex), 8);
        final List<Integer> early = draw(Seeded.of(4711L).fork(caseIndex), 8);
        assertEquals(early, late, "a case must replay from (seed, index) alone");
    }

    @Test
    void chanceStaysInsideTheRequestedShare() {
        final Seeded seeded = Seeded.of(7L);
        int hits = 0;
        for (int draw = 0; draw < 1000; draw++) {
            if (seeded.chance(30)) {
                hits++;
            }
        }
        assertTrue(hits > 200 && hits < 400, "30% of 1000 draws should land near 300, got " + hits);
        assertEquals(0, countOf(Seeded.of(1L), 0), "0% never fires");
        assertEquals(100, countOf(Seeded.of(1L), 100), "100% always fires");
    }

    private static int countOf(final Seeded seeded, final int percent) {
        int hits = 0;
        for (int draw = 0; draw < 100; draw++) {
            if (seeded.chance(percent)) {
                hits++;
            }
        }
        return hits;
    }

    private static List<Integer> draw(final Seeded seeded) {
        return draw(seeded, 10);
    }

    private static List<Integer> draw(final Seeded seeded, final int count) {
        final List<Integer> values = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            values.add(seeded.nextInt(1_000_000));
        }
        return values;
    }
}
