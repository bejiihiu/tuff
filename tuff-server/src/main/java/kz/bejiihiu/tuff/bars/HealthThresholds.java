package kz.bejiihiu.tuff.bars;

/**
 * Turns a raw number into a {@link BarHealth} band.
 *
 * <p>{@code lowerIsBetter} flips the comparison: heap fill is healthy while small, tps is healthy
 * while high. The two numbers must be ordered the way the comparison expects, which the configuration
 * loader guarantees by swapping a swapped pair instead of failing the boot.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 *
 * @param good          first band edge: at or below it for a lower-is-better metric, at or above it
 *                      otherwise
 * @param medium        second band edge
 * @param lowerIsBetter whether a small number is the healthy one
 */
public record HealthThresholds(double good, double medium, boolean lowerIsBetter) {

    /**
     * Validates the band order.
     *
     * @throws IllegalArgumentException if the two edges are the wrong way round
     */
    public HealthThresholds {
        if (lowerIsBetter ? good > medium : good < medium) {
            throw new IllegalArgumentException(
                "thresholds out of order: good=" + good + ", medium=" + medium + ", lowerIsBetter=" + lowerIsBetter);
        }
    }

    /**
     * Places a value in a band.
     *
     * @param value the raw number, for example a tps or a heap percentage
     * @return the band, {@link BarHealth#UNKNOWN} for a non-finite value
     */
    public BarHealth health(final double value) {
        if (!Double.isFinite(value)) {
            return BarHealth.UNKNOWN;
        }
        if (this.lowerIsBetter) {
            if (value <= this.good) {
                return BarHealth.GOOD;
            }
            return value <= this.medium ? BarHealth.MEDIUM : BarHealth.LOW;
        }
        if (value >= this.good) {
            return BarHealth.GOOD;
        }
        return value >= this.medium ? BarHealth.MEDIUM : BarHealth.LOW;
    }
}
