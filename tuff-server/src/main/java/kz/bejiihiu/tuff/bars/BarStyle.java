package kz.bejiihiu.tuff.bars;

import kz.bejiihiu.tuff.commands.TuffStyle;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

/**
 * Every line and every colour a bar can show, in one place.
 *
 * <p>The metrics own numbers and the store owns choices; this class owns how a bar looks. That split is
 * deliberate: a later style pass - a different mark, a compact wording - is an edit to this file alone,
 * not a hunt through five metrics. Colours are not chosen here; they come from {@link TuffStyle}.
 *
 * <p>Adventure's bossbar colour is a client side enum, not a hex value, so the brand mark carries the
 * shared Folia palette and the enum carries health as green, yellow, red. The actionbar has no fill to
 * carry anything, so there the mark itself is coloured by health. Every colour comes from
 * {@link TuffStyle}; this class only decides which one a reading gets.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class BarStyle {

    /**
     * The mark every bar line starts with.
     *
     * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore): its theme's mark, kept as
     * a constant here so a style pass changes it in one place.
     */
    public static final String MARK = "◆";

    /**
     * Colour of the brand mark and of the bar's name.
     *
     * <p>The palette is the Folia {@code /tps} one, owned by {@link TuffStyle}; a bar has no palette of
     * its own.
     */
    public static final TextColor BRAND = TuffStyle.HEADER;

    /**
     * Colour of a plain value.
     */
    public static final TextColor VALUE = TuffStyle.INFORMATION;

    /**
     * Colour of separators, units and anything secondary.
     */
    public static final TextColor MUTED = TuffStyle.SECONDARY;

    /**
     * Colour of a healthy reading.
     */
    public static final TextColor OK = TuffStyle.OK;

    /**
     * Colour of a reading past the good band.
     */
    public static final TextColor WARN = TuffStyle.WARN;

    /**
     * Colour of a reading past the middle band.
     */
    public static final TextColor DANGER = TuffStyle.BAD;

    private BarStyle() {
    }

    /**
     * Builds the line a surface draws.
     *
     * @param bar     which bar this is
     * @param reading the sampled values
     * @param surface the surface the line is drawn on, which decides the mark colour
     * @return the complete line, never {@code null}
     */
    public static Component line(final BarId bar, final BarReading reading, final BarSurface surface) {
        final TextColor markColour = surface == BarSurface.BOSSBAR ? BRAND : healthColour(reading.health());
        return Component.text(MARK + " ", markColour).append(body(bar, reading));
    }

    /**
     * Returns the clamped bossbar fill of a reading.
     *
     * @param reading the sampled values
     * @return the fill, {@code 0..1}
     */
    public static float progress(final BarReading reading) {
        if (!Double.isFinite(reading.fraction())) {
            return 0.0f;
        }
        return (float) Math.clamp(reading.fraction(), 0.0d, 1.0d);
    }

    /**
     * Maps health onto the colour enum the client understands.
     *
     * @param health the band of the reading
     * @return the bossbar colour
     */
    public static BossBar.Color bossBarColour(final BarHealth health) {
        return switch (health) {
            case GOOD -> BossBar.Color.GREEN;
            case MEDIUM -> BossBar.Color.YELLOW;
            case LOW -> BossBar.Color.RED;
            case UNKNOWN -> BossBar.Color.WHITE;
        };
    }

    /**
     * Maps health onto the colour of an actionbar mark.
     *
     * @param health the band of the reading
     * @return the mark colour
     */
    public static TextColor healthColour(final BarHealth health) {
        return switch (health) {
            case GOOD -> OK;
            case MEDIUM -> WARN;
            case LOW -> DANGER;
            case UNKNOWN -> MUTED;
        };
    }

    private static Component body(final BarId bar, final BarReading reading) {
        return switch (bar) {
            case RAM -> Component.text("RAM ", BRAND, TextDecoration.BOLD)
                .append(Component.text(raw(reading, "used"), VALUE))
                .append(Component.text("/", MUTED))
                .append(Component.text(raw(reading, "max"), VALUE))
                .append(Component.text(" GiB (", MUTED))
                .append(Component.text(raw(reading, "pct"), healthColour(reading.health())))
                .append(Component.text("%)", MUTED));
            case TPS -> Component.text("TPS ", BRAND, TextDecoration.BOLD)
                .append(Component.text(raw(reading, "tps"), healthColour(reading.health())))
                .append(Component.text(" · region ", MUTED))
                .append(Component.text(raw(reading, "region"), VALUE))
                .append(Component.text(" · " + raw(reading, "window"), MUTED));
            case MSPT -> Component.text("MSPT ", BRAND, TextDecoration.BOLD)
                .append(Component.text(raw(reading, "mspt"), healthColour(reading.health())))
                .append(Component.text(" " + raw(reading, "badge"), MUTED));
            case PLAYERS -> Component.text("Online ", BRAND, TextDecoration.BOLD)
                .append(Component.text(raw(reading, "online"), VALUE))
                .append(Component.text("/" + raw(reading, "max"), MUTED));
            case WORLD -> Component.text(raw(reading, "world"), BRAND, TextDecoration.BOLD)
                .append(Component.text(" · ", MUTED))
                .append(Component.text(raw(reading, "time"), VALUE))
                .append(Component.text(" · ", MUTED))
                .append(Component.text(raw(reading, "coords"), VALUE))
                .append(Component.text(" · " + raw(reading, "weather"), MUTED));
        };
    }

    private static String raw(final BarReading reading, final String key) {
        final String value = reading.values().get(key);
        return value == null ? BarFormats.UNKNOWN : value;
    }
}
