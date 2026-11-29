package kz.bejiihiu.tuff.bstats;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.bukkit.configuration.Configuration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Reads the two files bStats reporting depends on.
 *
 * <p>{@code config/tuff.yml} carries the operator's consent as {@code bstats.plugin-id}. The
 * {@code plugins/bStats/config.yml} file is the one every bStats service shares: it holds the
 * anonymous server uuid and the standard {@code enabled} opt-out that server owners already know
 * from other plugins.
 *
 * <p>Nothing here writes to {@code config/tuff.yml}. The bStats file is only created once an id is
 * set, so a server that never opted in leaves the bStats folder alone.
 */
@NullMarked
public final class BstatsConfig {

    /**
     * Dotted key of the service id inside {@code config/tuff.yml}.
     */
    public static final String ID_KEY = "bstats.plugin-id";

    private BstatsConfig() {
    }

    /**
     * Reads the operator's consent from {@code config/tuff.yml}.
     *
     * <p>{@code 0} and a missing key both mean "do not report". A value that is not a whole number
     * comes back as a problem instead of a guess, so the caller can log it once and stay off.
     *
     * @param tuffYml the Tuff configuration file
     * @return the id and, when the value is unusable, the one line worth logging
     */
    public static Result readId(final Path tuffYml) {
        final Configuration configuration;
        try {
            configuration = YamlConfiguration.loadConfiguration(tuffYml.toFile());
        } catch (final RuntimeException ex) {
            return new Result(0, tuffYml + " could not be read (" + ex.getMessage() + "), bStats stays off");
        }
        final Object raw = configuration.get(ID_KEY);
        if (raw == null) {
            return new Result(0, null);
        }
        if (raw instanceof final Number number) {
            return fromLong(number.longValue(), tuffYml);
        }
        if (raw instanceof final String text) {
            try {
                return fromLong(Long.parseLong(text.trim()), tuffYml);
            } catch (final NumberFormatException ex) {
                return invalid(raw, tuffYml);
            }
        }
        return invalid(raw, tuffYml);
    }

    /**
     * Reads (and on first use creates) the shared {@code plugins/bStats/config.yml}.
     *
     * <p>Called only when an id is set. A folder that cannot be written is not a reason to keep the
     * server from starting: the submission then goes out with an in-memory uuid.
     *
     * @param bstatsConfig the bStats configuration file
     * @return the standard bStats consent, with a usable uuid in every case
     */
    public static Consent readConsent(final Path bstatsConfig) {
        final YamlConfiguration configuration = YamlConfiguration.loadConfiguration(bstatsConfig.toFile());
        if (!configuration.isSet("serverUuid")) {
            configuration.addDefault("enabled", true);
            configuration.addDefault("serverUuid", UUID.randomUUID().toString());
            configuration.addDefault("logFailedRequests", false);
            configuration.options().header("""
                bStats (https://bstats.org) collects anonymous usage data for the authors of server
                software: how many servers run this build, how many players they serve and what they
                run the server on. It never sends player names, addresses or chat.
                Set enabled to false to turn it off for every service on this server.
                More on what is sent: https://bstats.org/docs/server-owners
                """).copyDefaults(true);
            try {
                final Path parent = bstatsConfig.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                configuration.save(bstatsConfig.toFile());
            } catch (final IOException ignored) {
                // an unwritable plugins folder must not stop the boot
            }
        }
        final String stored = configuration.getString("serverUuid");
        final String serverUuid = stored == null || stored.isBlank() ? UUID.randomUUID().toString() : stored;
        return new Consent(
            configuration.getBoolean("enabled", true),
            serverUuid,
            configuration.getBoolean("logFailedRequests", false)
        );
    }

    private static Result fromLong(final long value, final Path tuffYml) {
        if (value < 0 || value > Integer.MAX_VALUE) {
            return new Result(0, "bstats.plugin-id in " + tuffYml + " is " + value
                + ", which is not a bStats service id; bStats stays off");
        }
        return new Result((int) value, null);
    }

    private static Result invalid(final Object raw, final Path tuffYml) {
        return new Result(0, "bstats.plugin-id in " + tuffYml + " is '" + raw
            + "', which is not a whole number; bStats stays off");
    }

    /**
     * The operator's answer from {@code config/tuff.yml}.
     *
     * @param serviceId the bStats service id, {@code 0} when reporting is off
     * @param problem   the line to log when the value had to be rejected, {@code null} when it was
     *                  usable
     */
    public record Result(int serviceId, @Nullable String problem) {

        /**
         * Whether the value was usable, including the deliberate {@code 0}.
         *
         * @return {@code false} only for a value that had to be rejected
         */
        public boolean valid() {
            return this.problem == null;
        }

        /**
         * Whether a non-zero id was configured.
         *
         * @return {@code true} when the server should report
         */
        public boolean enabled() {
            return this.serviceId > 0;
        }
    }

    /**
     * The shared bStats consent, as found in {@code plugins/bStats/config.yml}.
     *
     * @param enabled           the standard per-server opt-out
     * @param serverUuid        the anonymous id bStats deduplicates servers by
     * @param logFailedRequests whether failed submissions should reach the log
     */
    public record Consent(boolean enabled, String serverUuid, boolean logFailedRequests) {
    }
}
