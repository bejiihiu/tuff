package kz.bejiihiu.tuff.maps;

import com.google.common.collect.Iterables;
import com.google.common.collect.LinkedHashMultiset;
import com.google.common.collect.Multiset;
import com.google.common.collect.Multisets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import kz.bejiihiu.tuff.parity.Seeded;
import net.minecraft.world.level.material.MapColor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pixel gate: for fifty thousand generated pixels the shipped tally must return the colour the
 * multiset path returned, including the ties.
 *
 * <p>A pixel is a list of sampled colours, so the whole decision is that list in and one colour out.
 * The reference side is the code the patch replaced ({@code LinkedHashMultiset} plus
 * {@code Multisets.copyHighestCountFirst}); the candidate side is the tally the patch calls. A failure
 * prints the case index and the samples, and {@code Seeded#fork} replays that case alone.
 */
@Timeout(600)
class MapColorTallyParityTest {

    /**
     * Seed of the whole gate.
     */
    private static final long SEED = 20261130L;

    /**
     * Pixels the gate runs.
     */
    private static final int PIXELS = 50_000;

    @Test
    void fiftyThousandSeededPixelsPickTheColourTheMultisetPicked() {
        final Seeded run = Seeded.of(SEED);
        final MapColorTally tally = new MapColorTally();
        int ties = 0;
        long samples = 0L;

        for (int caseIndex = 0; caseIndex < PIXELS; caseIndex++) {
            final Seeded seeded = run.fork(caseIndex);
            final List<MapColor> pixel = samples(seeded);
            final Map<MapColor, Integer> counts = count(pixel);
            final MapColor expected = reference(counts);
            if (tied(counts)) {
                ties++;
            }

            tally.reset();
            for (final MapColor color : pixel) {
                tally.add(color);
            }

            final MapColor actual = tally.dominant();
            final String replay = "case " + caseIndex + ", seed " + seeded.seed() + ", samples " + pixel;
            assertEquals(expected, actual, replay);
            // the colour is not the whole answer: the byte the map stores is id << 2 | brightness
            assertEquals(
                expected.getPackedId(MapColor.Brightness.NORMAL),
                actual.getPackedId(MapColor.Brightness.NORMAL),
                replay
            );
            assertEquals(counts.size(), tally.distinct(), replay);
            samples += pixel.size();
        }

        // a gate that never sees a tie cannot prove the tie-break, so the generator is checked as well
        System.out.println("[tuff-maps] parity: " + PIXELS + " pixels, seed " + SEED + ", 0 mismatches, "
            + ties + " tie case(s), " + samples + " sample(s)");
        assertTrue(ties > PIXELS / 10, "the generator must produce ties, got " + ties);
        assertTrue(samples > 10L * PIXELS, "the generator must produce several samples per pixel, got " + samples);
    }

    @Test
    void aTieGoesToTheColourThatWasSampledFirst() {
        final MapColorTally tally = new MapColorTally();

        tally.reset();
        tally.add(MapColor.GRASS);
        tally.add(MapColor.SAND);
        assertEquals(MapColor.GRASS, tally.dominant(), "grass was sampled first, so it keeps the tie");
        assertEquals(
            MapColor.GRASS.getPackedId(MapColor.Brightness.NORMAL),
            tally.dominant().getPackedId(MapColor.Brightness.NORMAL)
        );

        tally.reset();
        tally.add(MapColor.SAND);
        tally.add(MapColor.GRASS);
        assertEquals(MapColor.SAND, tally.dominant(), "sand was sampled first, so it keeps the tie");
    }

    @Test
    void anEmptyPixelIsNone() {
        final MapColorTally tally = new MapColorTally();
        tally.reset();
        assertEquals(0, tally.distinct());
        assertEquals(MapColor.NONE, tally.dominant(), "vanilla's getFirst default for an empty multiset");
    }

    @Test
    void theCeilingPixelIsItsSingleColourWhateverTheWeight() {
        final MapColorTally tally = new MapColorTally();

        tally.reset();
        tally.add(MapColor.DIRT, 10);
        assertEquals(1, tally.distinct());
        assertEquals(MapColor.DIRT, tally.dominant());

        tally.reset();
        tally.add(MapColor.STONE, 100);
        assertEquals(1, tally.distinct());
        assertEquals(MapColor.STONE, tally.dominant());
    }

    @Test
    void aWeightIsTheSameAsAddingTheColourThatManyTimes() {
        final MapColorTally weighted = new MapColorTally();
        final MapColorTally repeated = new MapColorTally();

        weighted.reset();
        repeated.reset();
        weighted.add(MapColor.STONE, 100);
        weighted.add(MapColor.DIRT, 99);
        for (int i = 0; i < 100; i++) {
            repeated.add(MapColor.STONE);
        }
        for (int i = 0; i < 99; i++) {
            repeated.add(MapColor.DIRT);
        }

        assertEquals(repeated.dominant(), weighted.dominant());
        assertEquals(repeated.distinct(), weighted.distinct());
    }

    @Test
    void theWholeColourIdSpaceFitsAndNothingGrows() {
        // MapColor refuses any id outside 0..63, so 64 slots bound every pixel; the game declares 62
        // colours and the spare ids resolve to NONE, which is why a full sweep has 62 distinct colours
        final Set<MapColor> declared = new LinkedHashSet<>();
        for (int id = 0; id < MapColorTally.CAPACITY; id++) {
            declared.add(MapColor.byId(id));
        }

        final MapColorTally tally = new MapColorTally();
        tally.reset();
        for (int id = 0; id < MapColorTally.CAPACITY; id++) {
            tally.add(MapColor.byId(id));
        }

        assertEquals(62, declared.size(), "the game declares 62 colours, ids 0..61");
        assertEquals(64, MapColorTally.CAPACITY, "and the bound the MapColor constructor enforces is 64");
        assertEquals(declared.size(), tally.distinct(), "one slot per id, nothing more");
        assertEquals(
            MapColor.NONE,
            tally.dominant(),
            "NONE is counted three times (ids 0, 62 and 63 all resolve to it), so it wins outright"
        );

        // a second round of the same ids may not add slots: the arrays are the id space, not a list
        for (int id = 0; id < MapColorTally.CAPACITY; id++) {
            tally.add(MapColor.byId(id));
        }
        assertEquals(declared.size(), tally.distinct());

        // the id space is the bound: MapColor refuses an id above it, so no pixel can overflow the arrays
        assertEquals(MapColor.NONE, MapColor.byId(MapColorTally.CAPACITY - 1), "an unregistered id resolves to NONE");
    }

    /**
     * The reference: what {@code MapItem.update} used to do with one pixel's samples.
     *
     * @param counts the samples of the pixel, in the order they were sampled
     * @return the first entry of {@code copyHighestCountFirst}, or {@link MapColor#NONE} when empty
     */
    private static MapColor reference(final Map<MapColor, Integer> counts) {
        final Multiset<MapColor> multiset = LinkedHashMultiset.create();
        counts.forEach((color, count) -> multiset.add(color, count));
        return Iterables.getFirst(Multisets.copyHighestCountFirst(multiset), MapColor.NONE);
    }

    private static Map<MapColor, Integer> count(final List<MapColor> pixel) {
        final Map<MapColor, Integer> counts = new LinkedHashMap<>();
        for (final MapColor color : pixel) {
            counts.merge(color, 1, Integer::sum);
        }
        return counts;
    }

    private static boolean tied(final Map<MapColor, Integer> counts) {
        int best = 0;
        int atBest = 0;
        for (final int count : counts.values()) {
            if (count > best) {
                best = count;
                atBest = 1;
            } else if (count == best) {
                atBest++;
            }
        }
        return atBest > 1;
    }

    /**
     * Builds one pixel: two to four distinct colours with counters that collide often, a long run every
     * now and then, and one case in fifty that fills the whole id space.
     *
     * @param seeded the case stream
     * @return the sampled colours in the order they were sampled
     */
    private static List<MapColor> samples(final Seeded seeded) {
        if (seeded.nextInt(50) == 0) {
            final List<MapColor> wide = new ArrayList<>(MapColorTally.CAPACITY);
            for (int id = 0; id < MapColorTally.CAPACITY; id++) {
                wide.add(MapColor.byId(id));
            }
            return wide;
        }

        final int distinct = 1 + seeded.nextInt(4);
        final MapColor[] chosen = new MapColor[distinct];
        final boolean[] used = new boolean[MapColorTally.CAPACITY];
        for (int i = 0; i < distinct; i++) {
            int id = seeded.nextInt(MapColorTally.CAPACITY);
            while (used[id]) {
                id = (id + 1) % MapColorTally.CAPACITY;
            }
            used[id] = true;
            chosen[i] = MapColor.byId(id);
        }

        final int shape = seeded.nextInt(4);
        final int[] left = new int[distinct];
        int total = 0;
        for (int i = 0; i < distinct; i++) {
            left[i] = switch (shape) {
                case 0 -> 1; // every colour once: a perfect tie
                case 1 -> 1 + seeded.nextInt(3); // small counts, ties are common
                case 2 -> seeded.nextInt(3) * 8; // runs, so a count reaches sixteen at most
                default -> 1 + seeded.nextInt(16);
            };
            total += left[i];
        }
        if (total == 0) {
            left[0] = 1;
            total = 1;
        }

        final List<MapColor> pixel = new ArrayList<>(total);
        while (total > 0) {
            final int pick = seeded.nextInt(distinct);
            if (left[pick] == 0) {
                continue;
            }
            left[pick]--;
            total--;
            pixel.add(chosen[pick]);
        }
        return pixel;
    }
}
