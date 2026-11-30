package kz.bejiihiu.tuff.bars;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

/**
 * Keeps one refresh task per player in line with their stored choice.
 *
 * <p>The shape exists to enforce the Folia rules rather than to describe them:
 *
 * <ul>
 *   <li>A player's bar is drawn by a repeat on that player's own task queue, through {@link BarTicker}.
 *       Reading their location for the region tps and sending the packet therefore both happen on the
 *       thread that owns them, which is the only thread where either is legal.</li>
 *   <li>This class never schedules anything itself and never touches a player outside a ticker task. The
 *       only work it does on its caller's thread is bookkeeping: a map lookup and a task cancel.</li>
 *   <li>{@link #reconcile} is called from the global region thread. It only compares the online player
 *       list with the running sessions, so a join starts a task and a quit drops one, without ever
 *       reading a player from a foreign thread.</li>
 * </ul>
 *
 * <p>There are no join and quit listeners, and that is a deliberate consequence of being a server rather
 * than a plugin: nothing here is registered in a plugin manager. A reconcile every second finds a new
 * player in well under the time it takes them to read the welcome message, and it also repairs drift a
 * listener would miss - a bar removed by a reload, a task that died with its region.
 *
 * <p>Draw calls are cheap on purpose: every metric reads either a volatile snapshot or one server call on
 * the player's own thread, and the bossbar is updated in place instead of being recreated.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class BarService {

    private final BarsConfig config;
    private final BarPreferences preferences;
    private final BarStore store;
    private final BarTicker ticker;
    private final BarRenderer renderer;
    private final Map<BarId, BarMetric> metrics;
    private final Supplier<Collection<? extends Player>> online;
    private final Consumer<String> warnings;
    private final @Nullable RamSampler sampler;

    private final Object sessionsLock = new Object();
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final Set<String> failing = ConcurrentHashMap.newKeySet();
    private volatile boolean running;

    /**
     * Creates the service. Nothing is scheduled until {@link #start()} runs.
     *
     * @param config      the parsed bars section
     * @param preferences the stored choices
     * @param store       where a changed choice is persisted
     * @param ticker      the per player scheduling seam
     * @param renderer    draws onto a player's screen
     * @param metrics     one metric per bar
     * @param online      the online player list, production passes {@code Bukkit::getOnlinePlayers}
     * @param warnings    where a failing bar and a failed write are reported
     * @param sampler     the heap sampler, or {@code null} in a test that provides its own readings
     */
    public BarService(
        final BarsConfig config,
        final BarPreferences preferences,
        final BarStore store,
        final BarTicker ticker,
        final BarRenderer renderer,
        final Map<BarId, BarMetric> metrics,
        final Supplier<Collection<? extends Player>> online,
        final Consumer<String> warnings,
        final @Nullable RamSampler sampler
    ) {
        this.config = config;
        this.preferences = preferences;
        this.store = store;
        this.ticker = ticker;
        this.renderer = renderer;
        this.metrics = Map.copyOf(metrics);
        this.online = online;
        this.warnings = warnings;
        this.sampler = sampler;
    }

    /**
     * Starts the heap sampler and marks the service live.
     */
    public void start() {
        this.running = true;
        final @Nullable RamSampler heap = this.sampler;
        if (heap != null) {
            heap.start(this.config.ram().intervalTicks());
        }
    }

    /**
     * Stops every repeat and the sampler.
     */
    public void stop() {
        this.running = false;
        final @Nullable RamSampler heap = this.sampler;
        if (heap != null) {
            heap.stop();
        }
        synchronized (this.sessionsLock) {
            for (final Session session : this.sessions.values()) {
                session.cancel();
            }
            this.sessions.clear();
        }
    }

    /**
     * Brings every online player's task in line with their stored choice.
     *
     * <p>Called on the global region thread on a fixed cadence, and again right after a toggle.
     */
    public void reconcile() {
        if (!this.running) {
            return;
        }
        final Set<UUID> present = new HashSet<>();
        for (final Player player : this.online.get()) {
            present.add(player.getUniqueId());
            this.ensure(player);
        }
        synchronized (this.sessionsLock) {
            for (final UUID uuid : List.copyOf(this.sessions.keySet())) {
                if (!present.contains(uuid)) {
                    this.forget(uuid);
                }
            }
        }
    }

    /**
     * Flips a bar for one player and persists the answer.
     *
     * @param player the player whose bar is flipped
     * @param bar    the bar to flip
     * @return the new state: {@code true} when the bar is now on
     */
    public boolean toggle(final Player player, final BarId bar) {
        final boolean enabled = this.preferences.toggle(player.getUniqueId(), bar);
        this.store.save(this.preferences.snapshot());
        this.ensure(player);
        return enabled;
    }

    /**
     * Returns the bar a player currently has.
     *
     * @param uuid the player
     * @return the bar, or {@code null} when none is chosen
     */
    public @Nullable BarId active(final UUID uuid) {
        return this.preferences.active(uuid);
    }

    /**
     * Stops a player's task without touching them, for a player who is gone.
     *
     * @param uuid the player who left
     */
    public void forget(final UUID uuid) {
        synchronized (this.sessionsLock) {
            final @Nullable Session session = this.sessions.remove(uuid);
            if (session != null) {
                session.cancel();
            }
        }
        this.renderer.forget(uuid);
    }

    /**
     * Tells whether a repeat is live for a player, for reports and for a test.
     *
     * @param uuid the player
     * @return {@code true} while a task is registered
     */
    public boolean isLive(final UUID uuid) {
        return this.sessions.containsKey(uuid);
    }

    private void ensure(final Player player) {
        if (!this.running) {
            return;
        }
        final UUID uuid = player.getUniqueId();
        synchronized (this.sessionsLock) {
            final @Nullable BarId wanted = this.preferences.active(uuid);
            final @Nullable Session session = this.sessions.get(uuid);
            if (wanted == null) {
                if (session != null) {
                    session.cancel();
                    this.sessions.remove(uuid);
                    this.ticker.run(player, () -> this.renderer.clear(player));
                }
                return;
            }
            if (session != null && session.bar() == wanted) {
                return;
            }
            if (session != null) {
                session.cancel();
            }
            final @Nullable BarMetric metric = this.metrics.get(wanted);
            if (metric == null) {
                this.sessions.remove(uuid);
                this.warn(wanted.key() + ":no-metric", "info bar " + wanted.key() + " has no metric, nothing to draw");
                return;
            }
            final Session started = new Session(wanted);
            this.sessions.put(uuid, started);
            started.handle(this.ticker.repeat(player, this.config.intervalTicks(wanted),
                () -> this.draw(player, started, metric)));
        }
    }

    private void draw(final Player player, final Session session, final BarMetric metric) {
        // a task queued before a toggle must not resurrect the bar it replaced
        if (!this.running || this.sessions.get(player.getUniqueId()) != session) {
            return;
        }
        try {
            final BarReading reading = metric.read(player);
            this.renderer.render(player, session.bar(), reading);
            this.failing.remove(session.bar().key());
        } catch (final RuntimeException ex) {
            // one bad tick must not kill the loop, and it must not flood the log either
            this.warn(session.bar().key(), "info bar " + session.bar().key() + " failed for "
                + player.getName() + ": " + ex.getMessage());
        }
    }

    private void warn(final String key, final String message) {
        if (this.failing.add(key)) {
            this.warnings.accept(message + " (further failures of this bar stay at fine)");
        }
    }

    /**
     * One live repeat and the bar it draws.
     */
    private static final class Session {

        private final BarId bar;
        private BarTicker.@Nullable TickHandle handle;

        private Session(final BarId bar) {
            this.bar = bar;
        }

        private BarId bar() {
            return this.bar;
        }

        private void handle(final BarTicker.TickHandle scheduled) {
            this.handle = scheduled;
        }

        private void cancel() {
            final BarTicker.@Nullable TickHandle scheduled = this.handle;
            if (scheduled != null) {
                scheduled.cancel();
            }
        }
    }
}
