package kz.bejiihiu.tuff.bars;

import org.jspecify.annotations.Nullable;

/**
 * One of the five windows the region tps api reports.
 *
 * <p>Folia keeps a 5s, 15s, 1m, 5m and 15m window per region. The one minute window is the calm
 * default: five seconds jumps with every hiccup and fifteen minutes lags a real problem by a quarter
 * of an hour.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public enum TpsWindow {

    /** The last five seconds. */
    FIVE_SECONDS("5s", 0),

    /** The last fifteen seconds. */
    FIFTEEN_SECONDS("15s", 1),

    /** The last minute. */
    ONE_MINUTE("1m", 2),

    /** The last five minutes. */
    FIVE_MINUTES("5m", 3),

    /** The last fifteen minutes. */
    FIFTEEN_MINUTES("15m", 4);

    private final String key;
    private final int index;

    TpsWindow(final String key, final int index) {
        this.key = key;
        this.index = index;
    }

    /**
     * Returns the name used in the configuration and in the bar title.
     *
     * @return the short name, for example {@code 1m}
     */
    public String key() {
        return this.key;
    }

    /**
     * Returns the position of this window in the array the server reports.
     *
     * @return the index into the five element tps array
     */
    public int index() {
        return this.index;
    }

    /**
     * Resolves a configured window.
     *
     * @param raw the text from the file
     * @return the window, or {@code null} when the text names none
     */
    public static @Nullable TpsWindow parse(final String raw) {
        final String trimmed = raw.trim();
        for (final TpsWindow window : values()) {
            if (window.key.equalsIgnoreCase(trimmed)) {
                return window;
            }
        }
        return null;
    }

    /**
     * Reads one entry of a reported tps array.
     *
     * @param reported the array the server returned, possibly {@code null}
     * @param window   the window to read
     * @return the value, or {@code null} when the array is absent or too short
     */
    public static @Nullable Double at(final double @Nullable [] reported, final TpsWindow window) {
        if (reported == null || window.index >= reported.length) {
            return null;
        }
        return reported[window.index];
    }
}
