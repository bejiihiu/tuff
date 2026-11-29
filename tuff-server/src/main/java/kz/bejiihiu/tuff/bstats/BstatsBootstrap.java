package kz.bejiihiu.tuff.bstats;

import io.papermc.paper.ServerBuildInfo;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import kz.bejiihiu.tuff.threads.bootstrap.ThreadsBootstrap;
import net.minecraft.server.MinecraftServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bukkit.Bukkit;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Starts bStats reporting for Tuff, once per process.
 *
 * <p>The operator's consent is {@code bstats.plugin-id} in {@code config/tuff.yml}. Without a
 * positive id this class builds nothing: no transport, no timer, no thread, no request. With an id
 * it also honours the shared {@code plugins/bStats/config.yml} opt-out, and then submits to the
 * service that id names.
 */
@NullMarked
public final class BstatsBootstrap {

    /**
     * The bStats data endpoint for a Bukkit-family server. The service id in the body selects the
     * page the data lands on.
     */
    static final URI ENDPOINT = URI.create("https://bstats.org/api/v2/data/bukkit");

    static final Path TUFF_CONFIG = Path.of("config", "tuff.yml");
    static final Path BSTATS_CONFIG = Path.of("plugins", "bStats", "config.yml");

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Logger LOGGER = LogManager.getLogger("Tuff/bStats");

    private static @Nullable BstatsReporter reporter;

    private BstatsBootstrap() {
    }

    /**
     * Starts reporting unless the operator left the id at {@code 0}.
     *
     * <p>Called from the dedicated server's init sequence, so it may not throw and may not block:
     * everything that can go wrong here is a log line and a disabled reporter.
     */
    public static synchronized void start() {
        if (reporter != null) {
            return;
        }
        try {
            start(TUFF_CONFIG, BSTATS_CONFIG, HttpBstatsTransport::new, BstatsBootstrap::detectProfile,
                () -> Bukkit.getOnlinePlayers().size(), Bukkit::getOnlineMode, BstatsBootstrap::serverRunning,
                ThreadsBootstrap::serviceThread, LOGGER::warn).ifPresent(started -> reporter = started);
        } catch (final RuntimeException ex) {
            LOGGER.warn("bStats reporting could not be started; nothing is sent", ex);
        }
    }

    /**
     * The testable start: same decision table, injectable files, transport and server facts.
     *
     * @param tuffConfig    the Tuff configuration file
     * @param bstatsConfig  the shared bStats configuration file
     * @param transports    builds the transport; not called when reporting is off
     * @param profile       the build and machine facts for the payload
     * @param players       players online at submission time
     * @param onlineMode    whether the server authenticates players
     * @param serverRunning whether a submission still makes sense
     * @param threads       the timer thread source; the {@code service} pool in production
     * @param warnings      where a rejected id or a failed submission is reported
     * @return the running reporter, or empty when nothing was started
     */
    static Optional<BstatsReporter> start(final Path tuffConfig, final Path bstatsConfig,
                                          final Supplier<BstatsTransport> transports,
                                          final Supplier<BstatsPayload.Profile> profile,
                                          final IntSupplier players, final BooleanSupplier onlineMode,
                                          final BooleanSupplier serverRunning, final BstatsThreads threads,
                                          final Consumer<String> warnings) {
        final BstatsConfig.Result id = BstatsConfig.readId(tuffConfig);
        final String problem = id.problem();
        if (problem != null) {
            warnings.accept(problem);
            return Optional.empty();
        }
        if (!id.enabled()) {
            // 0 is a real answer, not a mistake: leave bStats alone, do not even create the folder
            return Optional.empty();
        }
        final BstatsConfig.Consent consent = BstatsConfig.readConsent(bstatsConfig);
        if (!consent.enabled()) {
            return Optional.empty();
        }
        final Consumer<String> failures = consent.logFailedRequests() ? warnings : message -> {
        };
        final BstatsReporter created = new BstatsReporter(
            transports.get(),
            ENDPOINT,
            REQUEST_TIMEOUT,
            () -> BstatsPayload.toJson(profile.get(), id.serviceId(), consent.serverUuid(),
                players.getAsInt(), onlineMode.getAsBoolean()),
            serverRunning,
            failures,
            warnings,
            threads
        );
        created.start();
        return Optional.of(created);
    }

    private static BstatsPayload.Profile detectProfile() {
        final ServerBuildInfo info = ServerBuildInfo.buildInfo();
        return new BstatsPayload.Profile(
            info.asString(ServerBuildInfo.StringRepresentation.VERSION_SIMPLE),
            info.minecraftVersionId(),
            Bukkit.getVersion(),
            info.brandName(),
            System.getProperty("java.version", "unknown"),
            System.getProperty("os.name", "unknown"),
            System.getProperty("os.arch", "unknown"),
            System.getProperty("os.version", "unknown"),
            Runtime.getRuntime().availableProcessors()
        );
    }

    private static boolean serverRunning() {
        return !MinecraftServer.getServer().hasStopped();
    }
}
