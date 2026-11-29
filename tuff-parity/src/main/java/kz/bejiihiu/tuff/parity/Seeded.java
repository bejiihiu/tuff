package kz.bejiihiu.tuff.parity;

import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;

/**
 * A reproducible input generator: one seed in, the same cases out, forever.
 *
 * <p>A parity gate is only useful when a failure can be replayed. Everything random in a run therefore
 * comes from here, and a case carries the seed it was generated from, so a mismatch dump is a number
 * and an index rather than a story about what the input probably looked like.
 *
 * <p>Cases are generated from per-case streams ({@link #fork(long)}), not from one long stream. That
 * way adding, removing or reordering a case does not shift the inputs of every case after it, which is
 * what makes a replayed single case meaningful.
 */
public final class Seeded {

    /**
     * Odd 64-bit constant of the golden-ratio family, used to spread a fork salt over the seed bits.
     */
    private static final long FORK_MULTIPLIER = 0x9E3779B97F4A7C15L;

    private final long seed;
    private final SplittableRandom random;

    private Seeded(final long seed) {
        this.seed = seed;
        this.random = new SplittableRandom(seed);
    }

    /**
     * Creates a stream from a seed.
     *
     * @param seed the seed to replay from
     * @return the generator
     */
    public static Seeded of(final long seed) {
        return new Seeded(seed);
    }

    /**
     * Returns the seed this stream was created from.
     *
     * @return the seed
     */
    public long seed() {
        return this.seed;
    }

    /**
     * Derives an independent stream for one case.
     *
     * <p>The derived seed is a pure function of this seed and the salt, so the same
     * {@code (seed, salt)} pair always produces the same inputs, whatever else ran before.
     *
     * @param salt case index or any other stable discriminator
     * @return a fresh generator for that case
     */
    public Seeded fork(final long salt) {
        return new Seeded(mix(this.seed, salt));
    }

    /**
     * Mixes a seed and a salt into a derived seed.
     *
     * @param seed base seed
     * @param salt discriminator
     * @return the derived seed
     */
    public static long mix(final long seed, final long salt) {
        long mixed = seed ^ (salt + FORK_MULTIPLIER + (seed << 6) + (seed >>> 2));
        mixed = (mixed ^ (mixed >>> 33)) * 0xFF51AFD7ED558CCDL;
        return mixed ^ (mixed >>> 33);
    }

    /**
     * Returns a value in {@code [0, bound)}.
     *
     * @param bound exclusive upper bound, at least {@code 1}
     * @return the value
     * @throws IllegalArgumentException if the bound is not positive
     */
    public int nextInt(final int bound) {
        return this.random.nextInt(bound);
    }

    /**
     * Returns a value in {@code [origin, bound)}.
     *
     * @param origin inclusive lower bound
     * @param bound  exclusive upper bound
     * @return the value
     * @throws IllegalArgumentException if the range is empty
     */
    public int nextInt(final int origin, final int bound) {
        return this.random.nextInt(origin, bound);
    }

    /**
     * Returns a value in {@code [0, bound)}.
     *
     * @param bound exclusive upper bound, at least {@code 1}
     * @return the value
     * @throws IllegalArgumentException if the bound is not positive
     */
    public long nextLong(final long bound) {
        return this.random.nextLong(bound);
    }

    /**
     * Returns {@code true} with the given probability.
     *
     * <p>Takes an integer percentage instead of a double so a case generator stays readable and free of
     * floating point in the comparison path.
     *
     * @param percent probability in percent, {@code 0} to {@code 100}
     * @return the decision
     * @throws IllegalArgumentException if the percentage is outside {@code [0, 100]}
     */
    public boolean chance(final int percent) {
        if (percent < 0 || percent > 100) {
            throw new IllegalArgumentException("percent must be within [0, 100], got " + percent);
        }
        return this.nextInt(100) < percent;
    }

    /**
     * Returns a value in {@code [0.0, 1.0)}.
     *
     * @return the value
     */
    public double nextDouble() {
        return this.random.nextDouble();
    }

    /**
     * Picks one element of a list.
     *
     * @param values candidates, must not be empty
     * @param <T>    element type
     * @return the chosen element
     * @throws IllegalArgumentException if the list is empty
     */
    public <T> T pick(final List<T> values) {
        Objects.requireNonNull(values, "values");
        if (values.isEmpty()) {
            throw new IllegalArgumentException("cannot pick from an empty list");
        }
        return values.get(this.nextInt(values.size()));
    }

    /**
     * Picks one element of an array.
     *
     * @param values candidates, must not be empty
     * @param <T>    element type
     * @return the chosen element
     * @throws IllegalArgumentException if the array is empty
     */
    public <T> T pick(final T[] values) {
        Objects.requireNonNull(values, "values");
        if (values.length == 0) {
            throw new IllegalArgumentException("cannot pick from an empty array");
        }
        return values[this.nextInt(values.length)];
    }
}
