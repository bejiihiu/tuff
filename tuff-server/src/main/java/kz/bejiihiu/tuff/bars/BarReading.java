package kz.bejiihiu.tuff.bars;

import java.util.Map;
import java.util.Objects;

/**
 * One sampled bar value plus everything its line needs.
 *
 * <p>{@code fraction} drives the bossbar fill; a metric with no answer sets it to zero and says
 * {@link BarHealth#UNKNOWN}. The values are already formatted strings keyed by what the style asks
 * for, so the metric owns the number and the style owns the words.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 *
 * @param fraction the fill, {@code 0..1}, clamped when drawn
 * @param health   how the value compares to the configured thresholds
 * @param values   formatted values addressed by the style, keyed by name
 */
public record BarReading(double fraction, BarHealth health, Map<String, String> values) {

    /**
     * Freezes the reading.
     *
     * @throws NullPointerException if a component is {@code null}
     */
    public BarReading {
        Objects.requireNonNull(health, "health");
        values = Map.copyOf(values);
    }

    /**
     * Builds the reading of a metric that has nothing to show.
     *
     * @param values formatted placeholders, usually dashes
     * @return an empty bar in the unknown colour
     */
    public static BarReading unknown(final Map<String, String> values) {
        return new BarReading(0.0d, BarHealth.UNKNOWN, values);
    }
}
