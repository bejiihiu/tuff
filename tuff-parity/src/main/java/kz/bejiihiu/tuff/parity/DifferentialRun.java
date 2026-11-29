package kz.bejiihiu.tuff.parity;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import org.jspecify.annotations.Nullable;

/**
 * Runs a synchronous reference and an asynchronous candidate over the same inputs and reports where
 * they disagree.
 *
 * <p>The shape of a gate is always the same, so it lives in one place: generate or load cases, run the
 * reference on the region lane, run the candidate on the worker lane, compare the two results, keep the
 * first few mismatches with their inputs and produce a replayable dump for the first one.
 *
 * <p>Both sides get the same case object, and the case is expected to be immutable data: a synthetic
 * snapshot of whatever the real pipeline would have captured. Neither side may read anything the case
 * does not carry, which is what makes the comparison meaningful for an offload.
 *
 * @param <S> type of a case input
 * @param <R> type of a case result
 */
public final class DifferentialRun<S, R> {

    /**
     * Mismatches kept per run by default.
     *
     * <p>Enough to see a pattern (one bug repeated in five shapes) without turning a broken gate into a
     * megabyte of output.
     */
    private static final int DEFAULT_MAX_MISMATCHES = 5;

    private final String name;
    private final long seed;
    private final List<S> cases;
    private final Function<S, String> describe;
    private final Function<S, R> reference;
    private final Function<S, R> candidate;
    private final Difference<R> difference;
    private final ToLongFunction<R> weight;
    private final Lane region;
    private final Lane worker;
    private final int maxMismatches;

    private DifferentialRun(final Builder<S, R> builder) {
        this.name = builder.name;
        this.seed = builder.seed;
        this.cases = List.copyOf(builder.cases);
        this.describe = builder.describe;
        this.reference = builder.reference;
        this.candidate = builder.candidate;
        this.difference = builder.difference;
        this.weight = builder.weight;
        this.region = builder.region;
        this.worker = builder.worker;
        this.maxMismatches = builder.maxMismatches;
    }

    /**
     * Starts building a gate.
     *
     * @param name name shown in the report
     * @param <S>  type of a case input
     * @param <R>  type of a case result
     * @return the builder
     */
    public static <S, R> Builder<S, R> builder(final String name) {
        return new Builder<>(name);
    }

    /**
     * Runs every case on both lanes and compares the results.
     *
     * <p>A case that throws on either side is a mismatch, not an error: a candidate that cannot compute
     * an input the reference handled is exactly the failure this gate exists for.
     *
     * @return the report, never {@code null}
     */
    public ParityReport<S> run() {
        final List<Mismatch<S>> mismatches = new ArrayList<>();
        long referenceWeight = 0L;
        long candidateWeight = 0L;
        int mismatchCount = 0;
        for (int index = 0; index < this.cases.size(); index++) {
            final S input = this.cases.get(index);
            final long caseSeed = Seeded.mix(this.seed, index);
            final String description = this.describe.apply(input);
            final Outcome<R> expected = run(this.region, this.reference, input);
            final Outcome<R> actual = run(this.worker, this.candidate, input);
            referenceWeight += expected.weight(this.weight);
            candidateWeight += actual.weight(this.weight);
            if (expected.value() == null || actual.value() == null) {
                // a side threw: count it as a failure and record the first few
                mismatchCount++;
                if (mismatches.size() < this.maxMismatches) {
                    mismatches.add(new Mismatch<>(
                        index,
                        caseSeed,
                        input,
                        description,
                        expected.render(),
                        actual.render(),
                        expected.value() == null
                            ? "the reference threw " + expected.failure()
                            : "the candidate threw " + actual.failure(),
                        null
                    ));
                }
                continue;
            }
            final Difference.DifferenceResult different = this.difference.between(expected.value(), actual.value());
            if (different == null) {
                continue;
            }
            mismatchCount++;
            if (mismatches.size() < this.maxMismatches) {
                mismatches.add(new Mismatch<>(
                    index,
                    caseSeed,
                    input,
                    description,
                    expected.render(),
                    actual.render(),
                    different.description(),
                    different.byteDiff()
                ));
            }
        }
        return new ParityReport<>(
            this.name,
            this.seed,
            this.cases.size(),
            mismatchCount,
            mismatches,
            referenceWeight,
            candidateWeight
        );
    }

    private static <S, R> Outcome<R> run(final Lane lane, final Function<S, R> stage, final S input) {
        try {
            return new Outcome<>(Objects.requireNonNull(lane.call(() -> stage.apply(input)), "stage result"), null);
        } catch (final RuntimeException | Error failure) {
            return new Outcome<>(null, failure);
        } catch (final Exception failure) {
            return new Outcome<>(null, failure);
        }
    }

    /**
     * What one side produced for one case: a value, or the failure that stopped it.
     *
     * @param value   result, {@code null} when the side threw
     * @param failure the throwable, {@code null} when the side produced a value
     * @param <R>     result type
     */
    private record Outcome<R>(@Nullable R value, @Nullable Throwable failure) {

        String render() {
            return this.value == null ? "<threw " + this.failure + ">" : String.valueOf(this.value);
        }

        long weight(final ToLongFunction<R> weight) {
            return this.value == null ? 0L : weight.applyAsLong(this.value);
        }
    }

    /**
     * Builder of a differential run.
     *
     * @param <S> type of a case input
     * @param <R> type of a case result
     */
    public static final class Builder<S, R> {

        private final String name;
        private long seed = 0L;
        private List<S> cases = List.of();
        private Function<S, String> describe = String::valueOf;
        private @Nullable Function<S, R> reference;
        private @Nullable Function<S, R> candidate;
        private @Nullable Difference<R> difference;
        private ToLongFunction<R> weight = ignored -> 0L;
        private @Nullable Lane region;
        private @Nullable Lane worker;
        private int maxMismatches = DEFAULT_MAX_MISMATCHES;

        private Builder(final String name) {
            this.name = Objects.requireNonNull(name, "name");
        }

        /**
         * Sets the seed the run is replayed from.
         *
         * @param runSeed the seed
         * @return this builder
         */
        public Builder<S, R> seed(final long runSeed) {
            this.seed = runSeed;
            return this;
        }

        /**
         * Sets the cases to run.
         *
         * @param inputs case inputs, immutable by contract
         * @return this builder
         */
        public Builder<S, R> cases(final List<S> inputs) {
            this.cases = Objects.requireNonNull(inputs, "inputs");
            return this;
        }

        /**
         * Sets how a case input is rendered in the report.
         *
         * @param renderer renderer of one case input
         * @return this builder
         */
        public Builder<S, R> describe(final Function<S, String> renderer) {
            this.describe = Objects.requireNonNull(renderer, "renderer");
            return this;
        }

        /**
         * Sets the synchronous reference.
         *
         * @param stage the reference stage
         * @return this builder
         */
        public Builder<S, R> reference(final Function<S, R> stage) {
            this.reference = Objects.requireNonNull(stage, "stage");
            return this;
        }

        /**
         * Sets the asynchronous candidate.
         *
         * @param stage the candidate stage
         * @return this builder
         */
        public Builder<S, R> candidate(final Function<S, R> stage) {
            this.candidate = Objects.requireNonNull(stage, "stage");
            return this;
        }

        /**
         * Sets the comparison.
         *
         * @param comparator comparison of two case results
         * @return this builder
         */
        public Builder<S, R> difference(final Difference<R> comparator) {
            this.difference = Objects.requireNonNull(comparator, "comparator");
            return this;
        }

        /**
         * Sets how much one result stands for, for the totals in the report.
         *
         * <p>For a packet stream that is the payload byte count, which is what makes "the candidate
         * produced fewer bytes" visible at a glance.
         *
         * @param weigher weight of one result
         * @return this builder
         */
        public Builder<S, R> weight(final ToLongFunction<R> weigher) {
            this.weight = Objects.requireNonNull(weigher, "weigher");
            return this;
        }

        /**
         * Sets the lane the reference runs on.
         *
         * @param referenceLane usually {@link Lane.Lanes#region()}
         * @return this builder
         */
        public Builder<S, R> region(final Lane referenceLane) {
            this.region = Objects.requireNonNull(referenceLane, "referenceLane");
            return this;
        }

        /**
         * Sets the lane the candidate runs on.
         *
         * @param candidateLane usually {@link Lane.Lanes#worker(String)}
         * @return this builder
         */
        public Builder<S, R> worker(final Lane candidateLane) {
            this.worker = Objects.requireNonNull(candidateLane, "candidateLane");
            return this;
        }

        /**
         * Sets how many mismatches the report keeps.
         *
         * @param limit positive limit
         * @return this builder
         * @throws IllegalArgumentException if the limit is not positive
         */
        public Builder<S, R> maxMismatches(final int limit) {
            if (limit < 1) {
                throw new IllegalArgumentException("maxMismatches must be at least 1, got " + limit);
            }
            this.maxMismatches = limit;
            return this;
        }

        /**
         * Builds the run.
         *
         * @return the run
         * @throws IllegalStateException if a required stage is missing
         */
        public DifferentialRun<S, R> build() {
            if (this.reference == null || this.candidate == null || this.difference == null
                || this.region == null || this.worker == null) {
                throw new IllegalStateException(
                    "a differential run needs reference, candidate, difference, region and worker"
                );
            }
            return new DifferentialRun<>(this);
        }
    }
}
