package kz.bejiihiu.tuff.bars;

import java.util.Locale;

/**
 * Number formatting for bar values.
 *
 * <p>Locale root on purpose: the JVM default would hand a Russian client "18,4" while the line says
 * "18.4", and every bar value is a number followed by a unit that the style owns.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class BarFormats {

    /**
     * Marker for a value the metric could not read; a dash reads the same everywhere.
     */
    public static final String UNKNOWN = "—";

    private static final double BYTES_PER_GIB = 1024.0d * 1024.0d * 1024.0d;

    private static final long TICKS_PER_DAY = 24_000L;

    private static final long MINUTES_PER_DAY = 24L * 60L;

    private BarFormats() {
    }

    /**
     * Formats a byte count as gibibytes with one decimal.
     *
     * @param bytes heap size, negative values are treated as zero
     * @return the size in GiB, for example {@code 2.5}
     */
    public static String gibibytes(final long bytes) {
        return String.format(Locale.ROOT, "%.1f", Math.max(0L, bytes) / BYTES_PER_GIB);
    }

    /**
     * Formats a fraction as a whole percentage.
     *
     * @param fraction the share, clamped to {@code 0..1}
     * @return the percentage without the sign, for example {@code 42}
     */
    public static String percent(final double fraction) {
        final double clamped = Math.clamp(fraction, 0.0d, 1.0d);
        return String.format(Locale.ROOT, "%.0f", clamped * 100.0d);
    }

    /**
     * Formats a tps with one decimal.
     *
     * @param value ticks per second
     * @return the number, for example {@code 19.9}
     */
    public static String tps(final double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    /**
     * Formats a duration with one decimal.
     *
     * @param millis milliseconds
     * @return the number, for example {@code 12.5}
     */
    public static String millis(final double millis) {
        return String.format(Locale.ROOT, "%.1f", millis);
    }

    /**
     * Converts a Minecraft day time to a 24 hour clock.
     *
     * <p>Tick zero is 06:00 in game and a full day is 24000 ticks. A negative or rolled over time wraps
     * instead of printing nonsense.
     *
     * @param ticks world time
     * @return the clock in {@code HH:mm}
     */
    public static String clock(final long ticks) {
        final long dayTicks = Math.floorMod(ticks, TICKS_PER_DAY);
        final long minutes = ((dayTicks * MINUTES_PER_DAY / TICKS_PER_DAY) + 6L * 60L) % MINUTES_PER_DAY;
        return String.format(Locale.ROOT, "%02d:%02d", minutes / 60L, minutes % 60L);
    }

    /**
     * Tells how far the world is through its day.
     *
     * @param ticks world time
     * @return the share of the day as a whole percentage
     */
    public static String dayPercent(final long ticks) {
        return percent((double) Math.floorMod(ticks, TICKS_PER_DAY) / TICKS_PER_DAY);
    }
}
