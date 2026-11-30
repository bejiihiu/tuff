package kz.bejiihiu.tuff.bars;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.nio.file.Path;
import java.util.Map;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bukkit.Bukkit;
import org.jspecify.annotations.Nullable;

/**
 * Starts the info bars once and hands the running service to the command.
 *
 * <p>The entry point is the construction of the {@code /tuff} command, because that is the one place in
 * the server's own startup where Tuff code is guaranteed to run after the region schedulers exist. There
 * is no shutdown hook: every choice is written when it changes, so a stop cannot lose one, and the rules
 * for this fork do not allow a bare shutdown thread.
 *
 * <p>The reconcile loop is the only task this class owns. It runs on the global region scheduler and does
 * nothing but compare the online players with the running bar tasks; every player scoped read happens
 * later, on that player's own task.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class BarsBootstrap {

    private static final Logger LOGGER = LogManager.getLogger("Tuff/Bars");

    private static final Path CONFIG_FILE = Path.of("config", "tuff.yml");

    private static final Path STORE_FILE = Path.of("config", "tuff-bars.json");

    private static final long FIRST_RECONCILE_TICKS = 20L;

    private static volatile @Nullable BarService service;

    private static volatile @Nullable ScheduledTask reconcile;

    private BarsBootstrap() {
    }

    /**
     * Starts the service and its reconcile loop, unless that already happened.
     *
     * <p>Never throws: a server without bars is a server whose players see no bars, which is the default
     * anyway, and that is not a reason to fail a boot.
     */
    public static synchronized void start() {
        if (service != null) {
            return;
        }
        try {
            final BarsConfig config = BarsConfig.read(CONFIG_FILE, LOGGER::warn);
            final BarStore store = new BarStore(STORE_FILE, LOGGER::warn);
            final BarPreferences preferences = new BarPreferences(store.load());
            final ServerTaskOwner owner = new ServerTaskOwner();
            final RamSampler sampler = new RamSampler(owner);
            final Map<BarId, BarMetric> metrics = Map.of(
                BarId.RAM, new RamMetric(config.ram().thresholds(), sampler::snapshot),
                BarId.TPS, new TpsMetric(config.tps().thresholds(), config.tps().window()),
                BarId.MSPT, new MsptMetric(config.mspt().thresholds(), config.tps().window(), config.mspt().badge()),
                BarId.PLAYERS, new PlayersMetric(),
                BarId.WORLD, new WorldMetric()
            );
            final BarService started = new BarService(
                config,
                preferences,
                store,
                new PlayerBarTicker(owner),
                new BarRenderer(),
                metrics,
                Bukkit::getOnlinePlayers,
                LOGGER::warn,
                sampler
            );
            started.start();
            service = started;
            reconcile = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                owner,
                scheduled -> started.reconcile(),
                FIRST_RECONCILE_TICKS,
                config.reconcileTicks()
            );
            LOGGER.info(
                "Tuff bars started: {} stored choice(s), reconcile every {} tick(s), heap sampled every {} tick(s)",
                preferences.snapshot().size(),
                config.reconcileTicks(),
                config.ram().intervalTicks()
            );
        } catch (final RuntimeException ex) {
            LOGGER.warn("Tuff bars could not be started; players will not see any bar", ex);
        }
    }

    /**
     * Stops the service and its reconcile loop.
     */
    public static synchronized void stop() {
        final @Nullable ScheduledTask loop = reconcile;
        reconcile = null;
        if (loop != null) {
            loop.cancel();
        }
        final @Nullable BarService current = service;
        service = null;
        if (current != null) {
            current.stop();
        }
    }

    /**
     * Returns the running service.
     *
     * @return the service, or {@code null} before start or after a failed start
     */
    public static @Nullable BarService service() {
        return service;
    }
}
