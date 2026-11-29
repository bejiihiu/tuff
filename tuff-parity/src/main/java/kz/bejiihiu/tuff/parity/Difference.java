package kz.bejiihiu.tuff.parity;

import org.jspecify.annotations.Nullable;

/**
 * How two results of one case are compared.
 *
 * <p>Most gates compare packet streams, where "equal" means byte equality, not object equality. Others
 * compare plain values. The runner only asks this question and never decides it itself.
 *
 * @param <R> type of a case result
 */
@FunctionalInterface
public interface Difference<R> {

    /**
     * Compares the two results of one case.
     *
     * @param expected what the synchronous reference produced
     * @param actual   what the asynchronous candidate produced
     * @return the difference, or {@code null} when the two agree
     */
    @Nullable DifferenceResult between(R expected, R actual);

    /**
     * Byte level comparison for packet streams.
     *
     * @return a difference that reports the first differing byte
     */
    static Difference<ByteStream> bytes() {
        return (expected, actual) -> ByteDiff.first(expected, actual)
            .map(diff -> new DifferenceResult(diff.describe(), diff))
            .orElse(null);
    }

    /**
     * Value comparison for results that are not packet streams.
     *
     * @param <R> result type
     * @return a difference that reports both values
     */
    static <R> Difference<R> values() {
        return (expected, actual) -> expected.equals(actual)
            ? null
            : new DifferenceResult("expected " + expected + ", got " + actual, null);
    }

    /**
     * What is wrong with one case, in the two shapes a report needs.
     *
     * @param description one line naming the difference
     * @param byteDiff    structured location when the difference is a byte level one
     */
    record DifferenceResult(String description, @Nullable ByteDiff byteDiff) {
    }
}
