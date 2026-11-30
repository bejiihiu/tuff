package kz.bejiihiu.tuff.bars;

import java.util.Map;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

/**
 * Heap fill, read from the sampler's snapshot.
 *
 * <p>The reading is process wide: any thread may ask for it, and the answer does not depend on the
 * player. It is still read inside the player's own task, because that is where every bar is drawn.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class RamMetric implements BarMetric {

    private final HealthThresholds thresholds;
    private final HeapSource source;

    /**
     * Creates the metric.
     *
     * @param thresholds where the good and middle bands end, as heap percentages
     * @param source     the sampler snapshot, {@code null} before the first sample
     */
    public RamMetric(final HealthThresholds thresholds, final HeapSource source) {
        this.thresholds = thresholds;
        this.source = source;
    }

    @Override
    public BarId bar() {
        return BarId.RAM;
    }

    @Override
    public BarReading read(final Player player) {
        return this.readingOf(this.source.heap());
    }

    /**
     * Turns a snapshot into a reading, or into dashes when there is none.
     *
     * @param snapshot the last sample, or {@code null}
     * @return the reading, never {@code null}
     */
    public BarReading readingOf(final RamSampler.@Nullable Snapshot snapshot) {
        if (snapshot == null || snapshot.max() <= 0L) {
            return BarReading.unknown(Map.of(
                "used", BarFormats.UNKNOWN,
                "max", BarFormats.UNKNOWN,
                "pct", BarFormats.UNKNOWN
            ));
        }
        final double fraction = Math.clamp((double) snapshot.used() / snapshot.max(), 0.0d, 1.0d);
        return new BarReading(
            fraction,
            this.thresholds.health(fraction * 100.0d),
            Map.of(
                "used", BarFormats.gibibytes(snapshot.used()),
                "max", BarFormats.gibibytes(snapshot.max()),
                "pct", BarFormats.percent(fraction)
            )
        );
    }

    /**
     * Where the heap numbers come from; the sampler in production, a fixed value in a test.
     */
    @FunctionalInterface
    public interface HeapSource {

        /**
         * Returns the last heap sample.
         *
         * @return the sample, or {@code null} when nothing was sampled yet
         */
        RamSampler.@Nullable Snapshot heap();
    }
}
