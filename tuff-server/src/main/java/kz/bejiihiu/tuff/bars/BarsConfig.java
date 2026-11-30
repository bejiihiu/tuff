package kz.bejiihiu.tuff.bars;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import kz.bejiihiu.tuff.compute.config.ConfigProblem;
import org.bukkit.configuration.Configuration;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jspecify.annotations.Nullable;

/**
 * The {@code bars} section of {@code config/tuff.yml}.
 *
 * <p>Every value here is a number, a window or a unit. There is no {@code enabled} key and there will not
 * be one: a bar is a display preference of one player, and a server that switches bars off is a server
 * whose players cannot see what it is doing. What an administrator can tune is the cadence, the two band
 * edges that decide the colour and the words that carry the unit.
 *
 * <p>A broken value never costs a boot. It falls back to its default, is reported once as a
 * {@link ConfigProblem}, and the rest of the section is still read - the same contract the rest of
 * {@code tuff.yml} has.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore). The original also had a master
 * switch, per bar switches, a surface choice and a network bar; none of those exist here, see the report.
 *
 * @param reconcileTicks how often the service compares the online players with the stored choices
 * @param ram            heap bar values
 * @param tps            region tps bar values
 * @param mspt           region mspt bar values
 * @param players        online players bar values
 * @param world          world bar values
 */
public record BarsConfig(
    int reconcileTicks,
    BarsConfig.Ram ram,
    BarsConfig.Tps tps,
    BarsConfig.Mspt mspt,
    BarsConfig.Players players,
    BarsConfig.World world
) {

    /**
     * The section name in {@code config/tuff.yml}.
     */
    public static final String SECTION = "bars";

    private static final int MIN_INTERVAL_TICKS = 1;
    private static final int MAX_INTERVAL_TICKS = 600;

    private static final int DEFAULT_RECONCILE_TICKS = 40;
    private static final int DEFAULT_RAM_INTERVAL_TICKS = 20;
    private static final int DEFAULT_TPS_INTERVAL_TICKS = 20;
    private static final int DEFAULT_MSPT_INTERVAL_TICKS = 20;
    private static final int DEFAULT_PLAYERS_INTERVAL_TICKS = 40;
    private static final int DEFAULT_WORLD_INTERVAL_TICKS = 40;

    private static final double DEFAULT_RAM_GOOD = 60.0d;
    private static final double DEFAULT_RAM_MEDIUM = 80.0d;
    private static final double DEFAULT_TPS_GOOD = 18.0d;
    private static final double DEFAULT_TPS_MEDIUM = 15.0d;
    private static final double DEFAULT_MSPT_GOOD = 40.0d;
    private static final double DEFAULT_MSPT_MEDIUM = 50.0d;
    private static final String DEFAULT_MSPT_BADGE = "ms";

    private static final Set<String> ROOT_KEYS =
        Set.of("reconcile-ticks", "ram", "tps", "mspt", "players", "world");
    private static final Set<String> RAM_KEYS = Set.of("interval-ticks", "good-percent", "medium-percent");
    private static final Set<String> TPS_KEYS = Set.of("interval-ticks", "window", "good", "medium");
    private static final Set<String> MSPT_KEYS =
        Set.of("interval-ticks", "badge", "good-millis", "medium-millis");
    private static final Set<String> PLAYERS_KEYS = Set.of("interval-ticks");
    private static final Set<String> WORLD_KEYS = Set.of("interval-ticks");

    /**
     * Returns the values an untouched configuration produces.
     *
     * @return the shipped defaults
     */
    public static BarsConfig defaults() {
        return new BarsConfig(
            DEFAULT_RECONCILE_TICKS,
            new Ram(DEFAULT_RAM_INTERVAL_TICKS, new HealthThresholds(DEFAULT_RAM_GOOD, DEFAULT_RAM_MEDIUM, true)),
            new Tps(
                DEFAULT_TPS_INTERVAL_TICKS,
                TpsWindow.ONE_MINUTE,
                new HealthThresholds(DEFAULT_TPS_GOOD, DEFAULT_TPS_MEDIUM, false)
            ),
            new Mspt(
                DEFAULT_MSPT_INTERVAL_TICKS,
                DEFAULT_MSPT_BADGE,
                new HealthThresholds(DEFAULT_MSPT_GOOD, DEFAULT_MSPT_MEDIUM, true)
            ),
            new Players(DEFAULT_PLAYERS_INTERVAL_TICKS),
            new World(DEFAULT_WORLD_INTERVAL_TICKS)
        );
    }

    /**
     * Reads the section out of an already loaded file.
     *
     * @param configuration the loaded tree
     * @param problems      sink for every value that had to fall back
     * @return the parsed section, never {@code null}
     */
    public static BarsConfig parse(final Configuration configuration, final List<ConfigProblem> problems) {
        final BarsConfig defaults = defaults();
        final @Nullable ConfigurationSection root = configuration.getConfigurationSection(SECTION);
        if (root == null) {
            // the section is optional: a file that predates bars keeps the shipped behaviour
            return defaults;
        }
        final int reconcile = readInt(
            root, "reconcile-ticks", defaults.reconcileTicks(), SECTION + ".reconcile-ticks", problems);

        final @Nullable ConfigurationSection ramSection = root.getConfigurationSection("ram");
        final Ram ram = new Ram(
            readInt(ramSection, "interval-ticks", defaults.ram().intervalTicks(), SECTION + ".ram.interval-ticks", problems),
            lowerIsBetter(
                readDouble(ramSection, "good-percent", DEFAULT_RAM_GOOD, 0.0d, 100.0d,
                    SECTION + ".ram.good-percent", problems),
                readDouble(ramSection, "medium-percent", DEFAULT_RAM_MEDIUM, 0.0d, 100.0d,
                    SECTION + ".ram.medium-percent", problems),
                SECTION + ".ram",
                problems
            )
        );

        final @Nullable ConfigurationSection tpsSection = root.getConfigurationSection("tps");
        final Tps tps = new Tps(
            readInt(tpsSection, "interval-ticks", defaults.tps().intervalTicks(), SECTION + ".tps.interval-ticks", problems),
            readWindow(tpsSection, defaults.tps().window(), problems),
            higherIsBetter(
                readDouble(tpsSection, "good", DEFAULT_TPS_GOOD, 0.0d, 20.0d, SECTION + ".tps.good", problems),
                readDouble(tpsSection, "medium", DEFAULT_TPS_MEDIUM, 0.0d, 20.0d, SECTION + ".tps.medium", problems),
                SECTION + ".tps",
                problems
            )
        );

        final @Nullable ConfigurationSection msptSection = root.getConfigurationSection("mspt");
        final Mspt mspt = new Mspt(
            readInt(msptSection, "interval-ticks", defaults.mspt().intervalTicks(), SECTION + ".mspt.interval-ticks", problems),
            readBadge(msptSection, defaults.mspt().badge(), problems),
            lowerIsBetter(
                readDouble(msptSection, "good-millis", DEFAULT_MSPT_GOOD, 0.0d, 1_000.0d,
                    SECTION + ".mspt.good-millis", problems),
                readDouble(msptSection, "medium-millis", DEFAULT_MSPT_MEDIUM, 0.0d, 1_000.0d,
                    SECTION + ".mspt.medium-millis", problems),
                SECTION + ".mspt",
                problems
            )
        );

        final Players players = new Players(readInt(
            root.getConfigurationSection("players"), "interval-ticks", defaults.players().intervalTicks(),
            SECTION + ".players.interval-ticks", problems));
        final World world = new World(readInt(
            root.getConfigurationSection("world"), "interval-ticks", defaults.world().intervalTicks(),
            SECTION + ".world.interval-ticks", problems));

        return new BarsConfig(reconcile, ram, tps, mspt, players, world);
    }

    /**
     * Reads the section from a file, reporting what it had to fix.
     *
     * <p>A missing file is not a problem: the defaults are what a fresh server runs with. An unreadable
     * or unparsable one is reported and also falls back to the defaults.
     *
     * @param file     the configuration file
     * @param warnings where a problem is reported
     * @return the parsed section, never {@code null}
     */
    public static BarsConfig read(final Path file, final Consumer<String> warnings) {
        if (Files.notExists(file)) {
            return defaults();
        }
        final List<ConfigProblem> problems = new ArrayList<>();
        try {
            final YamlConfiguration configuration = new YamlConfiguration();
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                configuration.load(reader);
            }
            final BarsConfig config = parse(configuration, problems);
            for (final ConfigProblem problem : problems) {
                warnings.accept("bars config: " + problem);
            }
            return config;
        } catch (final IOException | InvalidConfigurationException ex) {
            warnings.accept("bars config: " + file + " could not be read (" + ex.getMessage() + "), using defaults");
            return defaults();
        }
    }

    /**
     * Renders the section as dotted keys, used by the default file fallback.
     *
     * @param config the section to render
     * @return ordered map of dotted key to display value
     */
    public static Map<String, String> flatten(final BarsConfig config) {
        final Map<String, String> flat = new LinkedHashMap<>();
        flat.put(SECTION + ".reconcile-ticks", Integer.toString(config.reconcileTicks()));
        flat.put(SECTION + ".ram.interval-ticks", Integer.toString(config.ram().intervalTicks()));
        flat.put(SECTION + ".ram.good-percent", Double.toString(config.ram().thresholds().good()));
        flat.put(SECTION + ".ram.medium-percent", Double.toString(config.ram().thresholds().medium()));
        flat.put(SECTION + ".tps.interval-ticks", Integer.toString(config.tps().intervalTicks()));
        flat.put(SECTION + ".tps.window", config.tps().window().key());
        flat.put(SECTION + ".tps.good", Double.toString(config.tps().thresholds().good()));
        flat.put(SECTION + ".tps.medium", Double.toString(config.tps().thresholds().medium()));
        flat.put(SECTION + ".mspt.interval-ticks", Integer.toString(config.mspt().intervalTicks()));
        flat.put(SECTION + ".mspt.badge", config.mspt().badge());
        flat.put(SECTION + ".mspt.good-millis", Double.toString(config.mspt().thresholds().good()));
        flat.put(SECTION + ".mspt.medium-millis", Double.toString(config.mspt().thresholds().medium()));
        flat.put(SECTION + ".players.interval-ticks", Integer.toString(config.players().intervalTicks()));
        flat.put(SECTION + ".world.interval-ticks", Integer.toString(config.world().intervalTicks()));
        return flat;
    }

    /**
     * Reports every key of the section that this build does not read.
     *
     * <p>Called by the main configuration parser, so a typo in the bars section is reported by the same
     * scan that reports a typo anywhere else in {@code tuff.yml}.
     *
     * @param section  the loaded section, or {@code null}
     * @param problems sink for every unknown key
     */
    public static void reportUnknownKeys(
        final @Nullable ConfigurationSection section,
        final List<ConfigProblem> problems
    ) {
        if (section == null) {
            return;
        }
        reportUnknownIn(section, SECTION, ROOT_KEYS, problems);
        reportUnknownIn(section.getConfigurationSection("ram"), SECTION + ".ram", RAM_KEYS, problems);
        reportUnknownIn(section.getConfigurationSection("tps"), SECTION + ".tps", TPS_KEYS, problems);
        reportUnknownIn(section.getConfigurationSection("mspt"), SECTION + ".mspt", MSPT_KEYS, problems);
        reportUnknownIn(section.getConfigurationSection("players"), SECTION + ".players", PLAYERS_KEYS, problems);
        reportUnknownIn(section.getConfigurationSection("world"), SECTION + ".world", WORLD_KEYS, problems);
    }

    /**
     * Returns how often a bar redraws itself.
     *
     * @param bar the bar
     * @return the configured period in ticks
     */
    public int intervalTicks(final BarId bar) {
        return switch (bar) {
            case RAM -> this.ram.intervalTicks();
            case TPS -> this.tps.intervalTicks();
            case MSPT -> this.mspt.intervalTicks();
            case PLAYERS -> this.players.intervalTicks();
            case WORLD -> this.world.intervalTicks();
        };
    }

    private static void reportUnknownIn(
        final @Nullable ConfigurationSection section,
        final String path,
        final Set<String> known,
        final List<ConfigProblem> problems
    ) {
        if (section == null) {
            return;
        }
        for (final String key : section.getKeys(false)) {
            if (!known.contains(key)) {
                problems.add(new ConfigProblem(path + "." + key, "unknown key, ignored"));
            }
        }
    }

    private static HealthThresholds lowerIsBetter(
        final double good,
        final double medium,
        final String path,
        final List<ConfigProblem> problems
    ) {
        if (good <= medium) {
            return new HealthThresholds(good, medium, true);
        }
        problems.add(new ConfigProblem(path, "good is above medium, swapping the thresholds"));
        return new HealthThresholds(medium, good, true);
    }

    private static HealthThresholds higherIsBetter(
        final double good,
        final double medium,
        final String path,
        final List<ConfigProblem> problems
    ) {
        if (good >= medium) {
            return new HealthThresholds(good, medium, false);
        }
        problems.add(new ConfigProblem(path, "good is below medium, swapping the thresholds"));
        return new HealthThresholds(medium, good, false);
    }

    private static int readInt(
        final @Nullable ConfigurationSection section,
        final String key,
        final int fallback,
        final String path,
        final List<ConfigProblem> problems
    ) {
        final @Nullable Double value = read(section, key, problems, path);
        if (value == null) {
            return fallback;
        }
        if (value < MIN_INTERVAL_TICKS || value > MAX_INTERVAL_TICKS || value != Math.rint(value)) {
            problems.add(new ConfigProblem(path,
                "must be a whole number of ticks between " + MIN_INTERVAL_TICKS + " and " + MAX_INTERVAL_TICKS
                    + ", got " + value + "; using " + fallback));
            return fallback;
        }
        return value.intValue();
    }

    private static double readDouble(
        final @Nullable ConfigurationSection section,
        final String key,
        final double fallback,
        final double min,
        final double max,
        final String path,
        final List<ConfigProblem> problems
    ) {
        final @Nullable Double value = read(section, key, problems, path);
        if (value == null) {
            return fallback;
        }
        if (!Double.isFinite(value) || value < min || value > max) {
            problems.add(new ConfigProblem(path,
                "must be between " + min + " and " + max + ", got " + value + "; using " + fallback));
            return fallback;
        }
        return value;
    }

    private static @Nullable Double read(
        final @Nullable ConfigurationSection section,
        final String key,
        final List<ConfigProblem> problems,
        final String path
    ) {
        if (section == null) {
            return null;
        }
        final Object raw = section.get(key);
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            return number.doubleValue();
        }
        if (raw instanceof String text) {
            try {
                return Double.parseDouble(text.trim());
            } catch (NumberFormatException _) {
                // reported below
            }
        }
        problems.add(new ConfigProblem(path, "expected a number, got '" + raw + "'; keeping the default"));
        return null;
    }

    private static String readBadge(
        final @Nullable ConfigurationSection section,
        final String fallback,
        final List<ConfigProblem> problems
    ) {
        final String path = SECTION + ".mspt.badge";
        if (section == null) {
            return fallback;
        }
        final @Nullable String raw = section.getString("badge");
        if (raw == null) {
            return fallback;
        }
        final String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 8) {
            problems.add(new ConfigProblem(path,
                "must be between 1 and 8 characters, got '" + raw + "'; using " + fallback));
            return fallback;
        }
        return trimmed;
    }

    private static TpsWindow readWindow(
        final @Nullable ConfigurationSection section,
        final TpsWindow fallback,
        final List<ConfigProblem> problems
    ) {
        if (section == null) {
            return fallback;
        }
        final @Nullable String raw = section.getString("window");
        if (raw == null) {
            return fallback;
        }
        final @Nullable TpsWindow window = TpsWindow.parse(raw);
        if (window == null) {
            problems.add(new ConfigProblem(SECTION + ".tps.window",
                "unknown window '" + raw + "', expected one of 5s, 15s, 1m, 5m or 15m; using " + fallback.key()));
            return fallback;
        }
        return window;
    }

    /**
     * Heap bar values.
     *
     * @param intervalTicks how often the bar redraws
     * @param thresholds    where the good and middle bands end, as heap percentages
     */
    public record Ram(int intervalTicks, HealthThresholds thresholds) {
    }

    /**
     * Region tps bar values.
     *
     * @param intervalTicks how often the bar redraws
     * @param window        which region window the bar shows
     * @param thresholds    where the good and middle bands end, in tps
     */
    public record Tps(int intervalTicks, TpsWindow window, HealthThresholds thresholds) {
    }

    /**
     * Region mspt bar values.
     *
     * @param intervalTicks how often the bar redraws
     * @param badge         the unit printed after the number
     * @param thresholds    where the good and middle bands end, in milliseconds
     */
    public record Mspt(int intervalTicks, String badge, HealthThresholds thresholds) {
    }

    /**
     * Online players bar values.
     *
     * @param intervalTicks how often the bar redraws
     */
    public record Players(int intervalTicks) {
    }

    /**
     * World bar values.
     *
     * @param intervalTicks how often the bar redraws
     */
    public record World(int intervalTicks) {
    }
}
