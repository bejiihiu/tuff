package kz.bejiihiu.tuff.maps;

import net.minecraft.world.level.material.MapColor;

/**
 * The colour counter of one map pixel: which {@link MapColor} won the samples of that pixel.
 *
 * <p>Vanilla builds a {@code LinkedHashMultiset} and copies it sorted by count for every pixel of every
 * band, which is at least ten objects per pixel and roughly a hundred and sixty thousand per tick for a
 * map whose whole window is redrawn. This keeps the same answer in two arrays: the colours in the order
 * they were first seen, and a count per colour id.
 *
 * <p>Sixty four slots are the whole id space, not a guess: {@link MapColor} refuses any id outside
 * {@code 0..63}, so there cannot be a sixty fifth distinct colour in a pixel and there is no growth
 * path here. The arrays are allocated once per band pass and reused for every pixel of it.
 *
 * <p>The winner is the first colour that reaches the highest count. That is not the same as the highest
 * count with any tie order: {@code Multisets.copyHighestCountFirst} sorts the entries by descending
 * count with a stable sort over the multiset's own iteration order, and {@code LinkedHashMultiset}
 * iterates in insertion order, so a tie stays with the colour that was sampled first.
 */
public final class MapColorTally {

    /**
     * One slot per possible colour id, {@code MapColor.NONE} included.
     */
    public static final int CAPACITY = 64;

    private final MapColor[] colors = new MapColor[CAPACITY];
    private final int[] counts = new int[CAPACITY];
    private int distinct;

    /**
     * Forgets the previous pixel.
     *
     * <p>Only the slots that were actually used are cleared, so a pixel that saw two colours costs two
     * writes and not sixty four.
     */
    public void reset() {
        for (int i = 0; i < this.distinct; i++) {
            this.counts[this.colors[i].id] = 0;
        }
        this.distinct = 0;
    }

    /**
     * Counts one sample.
     *
     * @param color the colour of the sampled block
     */
    public void add(final MapColor color) {
        this.add(color, 1);
    }

    /**
     * Counts {@code weight} samples at once.
     *
     * <p>The ceiling dimension picks a single colour for the whole pixel and brings its own weight, so
     * the weight never decides a tie by itself; it is here to stay faithful to the multiset call.
     *
     * @param color  the colour of the sampled block
     * @param weight how many samples it stands for
     */
    public void add(final MapColor color, final int weight) {
        final int seen = this.counts[color.id];
        if (seen == 0) {
            this.colors[this.distinct++] = color;
        }
        this.counts[color.id] = seen + weight;
    }

    /**
     * Returns the colour the vanilla multiset path would have returned.
     *
     * @return the most sampled colour, the earliest one on a tie, or {@link MapColor#NONE} when nothing
     *     was sampled
     */
    public MapColor dominant() {
        if (this.distinct == 0) {
            return MapColor.NONE;
        }
        MapColor best = this.colors[0];
        int bestCount = this.counts[best.id];
        for (int i = 1; i < this.distinct; i++) {
            final MapColor candidate = this.colors[i];
            final int candidateCount = this.counts[candidate.id];
            if (candidateCount > bestCount) { // strictly greater: a tie keeps the colour seen first
                best = candidate;
                bestCount = candidateCount;
            }
        }
        return best;
    }

    /**
     * Returns how many different colours the current pixel has seen.
     *
     * @return the number of used slots, {@code 0} to {@link #CAPACITY}
     */
    public int distinct() {
        return this.distinct;
    }
}
