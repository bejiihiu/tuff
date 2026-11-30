package kz.bejiihiu.tuff.commands;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.util.HSVLike;
import org.jspecify.annotations.Nullable;

/**
 * The one palette and the one layout every {@code /tuff} surface is painted with.
 *
 * <p>The colours are copied from Folia's {@code /tps} (the server health report): the blue family for
 * structure and the HSV gradient for measurements. The gradient is the same function
 * {@code CommandUtil.getColourForTPS}, {@code getColourForMSPT} and {@code getUtilisationColourRegion}
 * use, so a value lands on the same colour here as it does in {@code /tps}. The discrete
 * {@link #OK}/{@link #WARN}/{@link #BAD} colours are the ones Paper's {@code /tps} uses.
 *
 * <p>Reports stay plain text on purpose: {@link #report(List)} turns those lines into one Adventure
 * component, so the console and the smoke log keep seeing exactly the same bytes while a player sees
 * the palette. There is no second palette anywhere else.
 */
public final class TuffStyle {

    /**
     * Title of a report, from the Folia palette.
     */
    public static final TextColor HEADER = TextColor.color(79, 164, 240);

    /**
     * Labels and keys, from the Folia palette.
     */
    public static final TextColor PRIMARY = TextColor.color(48, 145, 237);

    /**
     * Secondary text: hints, separators and muted detail.
     */
    public static final TextColor SECONDARY = TextColor.color(104, 177, 240);

    /**
     * Values and the information they carry.
     */
    public static final TextColor INFORMATION = TextColor.color(145, 198, 243);

    /**
     * List bullets, the darkest step of the Folia palette.
     */
    public static final TextColor LIST = TextColor.color(33, 97, 188);

    /**
     * A reading inside the healthy band.
     */
    public static final TextColor OK = NamedTextColor.GREEN;

    /**
     * A reading that left the healthy band but is not critical yet.
     */
    public static final TextColor WARN = NamedTextColor.YELLOW;

    /**
     * A reading past the last band.
     */
    public static final TextColor BAD = NamedTextColor.RED;

    /**
     * Recognises the measurements that carry a threshold, so their numbers are painted by value.
     */
    private static final Pattern METRIC = Pattern.compile(
        "(?i)(?<![A-Za-z])(TPS|MSPT|CPU|LAG|UTILISATION)\\s+(-?\\d+(?:\\.\\d+)?)"
    );

    /**
     * The first number of a value, used when the key alone names the measurement.
     */
    private static final Pattern NUMBER = Pattern.compile("-?\\d+(?:\\.\\d+)?");

    private TuffStyle() {
    }

    /**
     * Paints a report title.
     *
     * @param text the whole title line
     * @return the title, bold and in the header colour
     */
    public static Component header(final String text) {
        return Component.text(text, HEADER, TextDecoration.BOLD);
    }

    /**
     * Paints a section label such as {@code problems (1):}.
     *
     * @param text the whole section line
     * @return the label, bold and in the header colour
     */
    public static Component section(final String text) {
        return Component.text(text, HEADER, TextDecoration.BOLD);
    }

    /**
     * Paints a key and its separator.
     *
     * @param label the key without the colon
     * @return the key followed by {@code ": "}
     */
    public static Component key(final String label) {
        return Component.text(label + ": ", PRIMARY);
    }

    /**
     * Paints a plain value, colouring any measurement it carries by its threshold.
     *
     * @param text the value
     * @return the value in the information colour
     */
    public static Component value(final String text) {
        return metrics(text, INFORMATION);
    }

    /**
     * Paints muted detail.
     *
     * @param text the detail
     * @return the detail in the secondary colour
     */
    public static Component detail(final String text) {
        return metrics(text, SECONDARY);
    }

    /**
     * Paints a phrased notice.
     *
     * @param text the notice
     * @return the notice in the secondary colour
     */
    public static Component notice(final String text) {
        return Component.text(text, SECONDARY);
    }

    /**
     * Paints a success sentence.
     *
     * @param text the sentence
     * @return the sentence in the ok colour
     */
    public static Component ok(final String text) {
        return Component.text(text, OK);
    }

    /**
     * Paints a sentence that needs attention.
     *
     * @param text the sentence
     * @return the sentence in the warn colour
     */
    public static Component warn(final String text) {
        return Component.text(text, WARN);
    }

    /**
     * Paints a refusal or a failure.
     *
     * @param text the sentence
     * @return the sentence in the bad colour
     */
    public static Component bad(final String text) {
        return Component.text(text, BAD);
    }

    /**
     * Paints a refusal or a failure.
     *
     * @param text the sentence
     * @return the sentence in the bad colour
     */
    public static Component error(final String text) {
        return Component.text(text, BAD);
    }

    /**
     * Returns the separator between two values on one line.
     *
     * @return a spaced pipe in the label colour
     */
    public static Component separator() {
        return Component.text(" | ", PRIMARY);
    }

    /**
     * Returns the bullet Folia puts in front of a list row.
     *
     * @return the bullet in the list colour, bold
     */
    public static Component bullet() {
        return Component.text(" - ", LIST, TextDecoration.BOLD);
    }

    /**
     * Paints one body line: {@code key: value} when it has a key, a section label when it ends with a
     * colon, muted detail otherwise. The text is never changed, only coloured.
     *
     * @param text the line
     * @return the painted line
     */
    public static Component line(final String text) {
        final String indent = leadingWhitespace(text);
        final int colon = text.indexOf(": ", indent.length());
        if (colon > indent.length()) {
            final String label = text.substring(indent.length(), colon);
            final String rest = text.substring(colon + 2);
            return Component.text(indent, PRIMARY).append(key(label)).append(valueFor(label, rest));
        }
        if (text.endsWith(":")) {
            return section(text);
        }
        return detail(text);
    }

    /**
     * Paints the first line of a report: a title when it looks like one, a notice otherwise.
     *
     * @param text the first line
     * @return the painted line
     */
    public static Component title(final String text) {
        if (text.indexOf(": ") >= 0 || text.endsWith(":")) {
            return header(text);
        }
        return notice(text);
    }

    /**
     * Turns a plain report into one component, keeping the text byte for byte.
     *
     * @param lines the report lines, never empty
     * @return the painted report, one line per source line
     */
    public static Component report(final List<String> lines) {
        Component out = Component.empty();
        for (int index = 0; index < lines.size(); index++) {
            if (index > 0) {
                out = out.append(Component.newline());
            }
            out = out.append(index == 0 ? title(lines.get(index)) : line(lines.get(index)));
        }
        return out;
    }

    /**
     * Returns the health band of a tps reading.
     *
     * <p>The cut-offs are the ones Folia's gradient uses: the healthy piece ends at 18 tps, the warn
     * piece at 15, and everything below is bad.
     *
     * @param tps ticks per second
     * @return the band
     */
    public static Band tpsBand(final double tps) {
        final double difference = Math.min(Math.abs(20.0d - tps), 20.0d);
        if (difference <= 2.0d) {
            return Band.OK;
        }
        return difference <= 5.0d ? Band.WARN : Band.BAD;
    }

    /**
     * Returns the health band of a mspt reading.
     *
     * <p>The cut-offs are the first two pieces of Folia's gradient: 15 ms and 25 ms. The later pieces
     * (35 and 40 ms) are all bad.
     *
     * @param mspt milliseconds per tick
     * @return the band
     */
    public static Band msptBand(final double mspt) {
        final double clamped = Math.min(Math.abs(mspt), 50.0d);
        if (clamped <= 15.0d) {
            return Band.OK;
        }
        return clamped <= 25.0d ? Band.WARN : Band.BAD;
    }

    /**
     * Returns the health band of a utilisation reading.
     *
     * @param utilisation fraction between {@code 0.0} and {@code 1.0}, or a percentage over 100
     * @return the band, resolved through {@link #msptBand(double)} the way Folia resolves it
     */
    public static Band utilisationBand(final double utilisation) {
        return msptBand(utilisation * 50.0d);
    }

    /**
     * Returns the colour of a band.
     *
     * @param band the band
     * @return the ok, warn or bad colour
     */
    public static TextColor state(final Band band) {
        return switch (band) {
            case OK -> NamedTextColor.GREEN;
            case WARN -> NamedTextColor.YELLOW;
            case BAD -> NamedTextColor.RED;
        };
    }

    /**
     * Maps a tps reading onto the Folia gradient.
     *
     * @param tps ticks per second
     * @return the colour Folia's {@code /tps} would use
     */
    public static TextColor tps(final double tps) {
        final double difference = Math.min(Math.abs(20.0d - tps), 20.0d);
        final double coordinate;
        if (difference <= 2.0d) {
            // >= 18 tps
            coordinate = 70.0d + ((140.0d - 70.0d) / (0.0d - 2.0d)) * (difference - 2.0d);
        } else if (difference <= 5.0d) {
            // >= 15 tps
            coordinate = 30.0d + ((70.0d - 30.0d) / (2.0d - 5.0d)) * (difference - 5.0d);
        } else if (difference <= 10.0d) {
            // >= 10 tps
            coordinate = 10.0d + ((30.0d - 10.0d) / (5.0d - 10.0d)) * (difference - 10.0d);
        } else {
            // >= 0.0 tps
            coordinate = 0.0d + ((10.0d - 0.0d) / (10.0d - 20.0d)) * (difference - 20.0d);
        }
        return gradient(coordinate);
    }

    /**
     * Maps a mspt reading onto the Folia gradient.
     *
     * @param mspt milliseconds per tick
     * @return the colour Folia's {@code /tps} would use
     */
    public static TextColor mspt(final double mspt) {
        final double clamped = Math.min(Math.abs(mspt), 50.0d);
        final double coordinate;
        if (clamped <= 15.0d) {
            coordinate = 130.0d + ((140.0d - 130.0d) / (0.0d - 15.0d)) * (clamped - 15.0d);
        } else if (clamped <= 25.0d) {
            coordinate = 90.0d + ((130.0d - 90.0d) / (15.0d - 25.0d)) * (clamped - 25.0d);
        } else if (clamped <= 35.0d) {
            coordinate = 30.0d + ((90.0d - 30.0d) / (25.0d - 35.0d)) * (clamped - 35.0d);
        } else if (clamped <= 40.0d) {
            coordinate = 15.0d + ((30.0d - 15.0d) / (35.0d - 40.0d)) * (clamped - 40.0d);
        } else {
            coordinate = 0.0d + ((15.0d - 0.0d) / (40.0d - 50.0d)) * (clamped - 50.0d);
        }
        return gradient(coordinate);
    }

    /**
     * Maps a utilisation reading onto the Folia gradient.
     *
     * @param utilisation fraction between {@code 0.0} and {@code 1.0}
     * @return the colour Folia's {@code /tps} would use, assuming a 20 tps tick
     */
    public static TextColor utilisation(final double utilisation) {
        return mspt(utilisation * 50.0d);
    }

    private static Component valueFor(final String label, final String rest) {
        final String lower = label.toLowerCase(Locale.ROOT);
        if (lower.equals("cpu") || lower.equals("lag") || lower.contains("utilisation")) {
            final @Nullable Double percent = firstNumber(rest);
            if (percent != null) {
                return Component.text(rest, utilisation(percent / 100.0d));
            }
        } else if (lower.endsWith("tps")) {
            final @Nullable Double reading = firstNumber(rest);
            if (reading != null) {
                return Component.text(rest, tps(reading));
            }
        } else if (lower.contains("mspt")) {
            final @Nullable Double reading = firstNumber(rest);
            if (reading != null) {
                return Component.text(rest, mspt(reading));
            }
        }
        return metrics(rest, INFORMATION);
    }

    private static Component metrics(final String text, final TextColor base) {
        final Matcher matcher = METRIC.matcher(text);
        Component out = Component.empty();
        int cursor = 0;
        while (matcher.find()) {
            if (matcher.start() > cursor) {
                out = out.append(Component.text(text.substring(cursor, matcher.start()), base));
            }
            out = out.append(Component.text(matcher.group(), metricColour(matcher.group(1), matcher.group(2))));
            cursor = matcher.end();
        }
        if (cursor < text.length()) {
            out = out.append(Component.text(text.substring(cursor), base));
        }
        return out;
    }

    private static TextColor metricColour(final String metric, final String number) {
        final double value;
        try {
            value = Double.parseDouble(number);
        } catch (NumberFormatException _) {
            return INFORMATION;
        }
        return switch (metric.toUpperCase(Locale.ROOT)) {
            case "TPS" -> tps(value);
            case "MSPT" -> mspt(value);
            case "CPU", "LAG", "UTILISATION" -> utilisation(value / 100.0d);
            default -> INFORMATION;
        };
    }

    private static @Nullable Double firstNumber(final String text) {
        final Matcher matcher = NUMBER.matcher(text);
        if (!matcher.find()) {
            return null;
        }
        try {
            return Double.valueOf(matcher.group());
        } catch (NumberFormatException _) {
            return null;
        }
    }

    private static TextColor gradient(final double coordinate) {
        return TextColor.color(HSVLike.hsvLike((float) (coordinate / 360.0d), 85.0f / 100.0f, 80.0f / 100.0f));
    }

    private static String leadingWhitespace(final String text) {
        int index = 0;
        while (index < text.length() && Character.isWhitespace(text.charAt(index))) {
            index++;
        }
        return text.substring(0, index);
    }

    /**
     * The three health bands a threshold produces.
     */
    public enum Band {

        /**
         * Inside the healthy band.
         */
        OK,

        /**
         * Past the healthy band, not past the last one.
         */
        WARN,

        /**
         * Past the last band.
         */
        BAD
    }
}
