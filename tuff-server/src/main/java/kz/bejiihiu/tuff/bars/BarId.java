package kz.bejiihiu.tuff.bars;

import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The bars this server can draw, and where each one is drawn.
 *
 * <p>Names are Purpur compatible on purpose: {@code /rambar} and {@code /tpsbar} are muscle memory for
 * anyone coming from a Purpur server. The surface is a property of the bar rather than a setting,
 * because a progress bar only makes sense where there is a bar to fill.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public enum BarId {

    /** Heap used against the maximum heap, filled by the heap fraction. */
    RAM("ram", BarSurface.BOSSBAR),

    /** The tps of the region the player stands in, filled by tps over twenty. */
    TPS("tps", BarSurface.BOSSBAR),

    /** Milliseconds per tick of the player's region, filled by the time over fifty. */
    MSPT("mspt", BarSurface.BOSSBAR),

    /** Online players against the slot limit. */
    PLAYERS("players", BarSurface.ACTIONBAR),

    /** The player's world, its clock, the weather and their coordinates. */
    WORLD("world", BarSurface.ACTIONBAR);

    private final String key;
    private final BarSurface surface;

    BarId(final String key, final BarSurface surface) {
        this.key = key;
        this.surface = surface;
    }

    /**
     * Returns the name used in the configuration, the store and the command argument.
     *
     * @return the lower case key of this bar
     */
    public String key() {
        return this.key;
    }

    /**
     * Returns where this bar is drawn.
     *
     * @return the surface of this bar
     */
    public BarSurface surface() {
        return this.surface;
    }

    /**
     * Returns the standalone command that toggles this bar.
     *
     * @return the command name without the leading slash, for example {@code rambar}
     */
    public String commandName() {
        return this.key + "bar";
    }

    /**
     * Returns the label shown in command feedback and in the bar title.
     *
     * @return the upper case key, for example {@code RAM}
     */
    public String label() {
        return this.key.toUpperCase(Locale.ROOT);
    }

    /**
     * Resolves a key from the file, a command argument or the store.
     *
     * @param raw the text to read
     * @return the bar, or {@code null} when the text names none
     */
    public static @Nullable BarId byKey(final String raw) {
        final String trimmed = raw.trim();
        for (final BarId bar : values()) {
            if (bar.key.equalsIgnoreCase(trimmed)) {
                return bar;
            }
        }
        return null;
    }
}
