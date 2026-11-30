package kz.bejiihiu.tuff.bars;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The service state machine: toggle, replace, quit and rejoin.
 *
 * <p>The ticker is a recorder instead of a scheduler, so "the task ran" is an explicit call in the test
 * and every metric read is checked against the fact that it happened inside that task. That is the
 * threading claim in executable form: if the service ever read a player from its own caller's thread, the
 * probe metric below would see it and the test would say so.
 */
class BarServiceTest {

    @TempDir
    Path directory;

    private final UUID uuid = UUID.fromString("00000000-0000-0000-0000-0000000000aa");

    private final Player player = Mockito.mock(Player.class);

    private final RecordingTicker ticker = new RecordingTicker();

    private final BarRenderer renderer = new BarRenderer();

    private final List<Player> online = new ArrayList<>();

    private final List<String> warnings = new ArrayList<>();

    private final Map<BarId, ProbeMetric> metrics = new LinkedHashMap<>();

    private Path storeFile;

    private BarService service;

    @BeforeEach
    void setUp() {
        Mockito.when(this.player.getUniqueId()).thenReturn(this.uuid);
        Mockito.when(this.player.getName()).thenReturn("Alice");
        for (final BarId bar : BarId.values()) {
            this.metrics.put(bar, new ProbeMetric(bar));
        }
        this.storeFile = this.directory.resolve("tuff-bars.json");
        this.service = this.newService();
        this.service.start();
    }

    @Test
    void togglingABarStartsOneTaskAndDrawsInsideIt() {
        assertTrue(this.service.toggle(this.player, BarId.RAM), "the first toggle turns the bar on");

        assertEquals(1, this.ticker.tasks.size(), "one repeat per player");
        assertEquals(
            BarsConfig.defaults().intervalTicks(BarId.RAM),
            this.ticker.tasks.get(0).periodTicks(),
            "the configured cadence of the ram bar"
        );
        assertTrue(this.service.isLive(this.uuid));

        this.ticker.tasks.get(0).fire();

        final ProbeMetric probe = this.metrics.get(BarId.RAM);
        assertEquals(1, probe.reads.size(), "one read per draw");
        assertFalse(probe.outsideTask, "the metric is read on the player's task, not on the caller's thread");
        assertEquals(BarId.RAM, this.service.active(this.uuid));
    }

    @Test
    void togglingAnotherBarReplacesTheFirst() {
        this.service.toggle(this.player, BarId.RAM);
        final RecordingTicker.Task first = this.ticker.tasks.get(0);

        assertTrue(this.service.toggle(this.player, BarId.TPS));

        assertTrue(first.cancelled(), "the displaced bar stops repeating");
        assertEquals(2, this.ticker.tasks.size());
        assertEquals(BarId.TPS, this.service.active(this.uuid), "one bar per player");

        this.ticker.tasks.get(1).fire();
        assertEquals(1, this.metrics.get(BarId.TPS).reads.size());
        assertEquals(0, this.metrics.get(BarId.RAM).reads.size(), "the replaced bar draws nothing");
    }

    @Test
    void togglingTheActiveBarAgainTurnsItOffAndClearsTheScreen() {
        this.service.toggle(this.player, BarId.RAM);
        final RecordingTicker.Task task = this.ticker.tasks.get(0);
        task.fire();
        assertNotNull(this.renderer.heldBy(this.uuid), "the bossbar is on screen");

        assertFalse(this.service.toggle(this.player, BarId.RAM), "the second toggle turns it off");

        assertTrue(task.cancelled());
        assertFalse(this.service.isLive(this.uuid));
        assertNull(this.renderer.heldBy(this.uuid), "the bar is hidden when the choice goes away");
    }

    @Test
    void aQuitStopsTheTaskAndARejoinStartsItAgain() {
        this.service.toggle(this.player, BarId.RAM);
        final RecordingTicker.Task task = this.ticker.tasks.get(0);
        this.online.add(this.player);
        this.service.reconcile();
        assertEquals(1, this.ticker.tasks.size(), "already live, so reconcile must not stack a second task");

        this.online.clear();
        this.service.reconcile();

        assertTrue(task.cancelled(), "a departed player's task is cancelled");
        assertFalse(this.service.isLive(this.uuid));

        this.online.add(this.player);
        this.service.reconcile();

        assertEquals(2, this.ticker.tasks.size(), "the stored choice starts a fresh task");
        assertEquals(BarId.RAM, this.service.active(this.uuid));
        assertTrue(this.service.isLive(this.uuid));
    }

    @Test
    void theChoiceSurvivesTheServiceRestarting() {
        this.service.toggle(this.player, BarId.WORLD);
        this.service.stop();

        final BarService restarted = this.newService();
        restarted.start();

        assertEquals(BarId.WORLD, restarted.active(this.uuid), "the store is the memory");
        assertTrue(Files.exists(this.storeFile));
    }

    @Test
    void aStaleTaskFromBeforeAToggleDrawsNothing() {
        this.service.toggle(this.player, BarId.RAM);
        final RecordingTicker.Task ram = this.ticker.tasks.get(0);
        this.service.toggle(this.player, BarId.TPS);

        ram.fire();

        assertEquals(0, this.metrics.get(BarId.RAM).reads.size(), "a cancelled task must not resurrect its bar");
    }

    @Test
    void aFailingMetricIsReportedOnceAndDoesNotKillTheLoop() {
        this.metrics.get(BarId.RAM).failAlso = true;
        this.service.toggle(this.player, BarId.RAM);

        this.ticker.tasks.get(0).fire();
        this.ticker.tasks.get(0).fire();

        assertEquals(2, this.metrics.get(BarId.RAM).reads.size(), "the repeat keeps going");
        assertEquals(1, this.warnings.size(), () -> "one warning, not one per tick: " + this.warnings);
        assertTrue(this.warnings.get(0).contains("failed"), this.warnings.get(0));
    }

    @Test
    void aPlayerWithNoChoiceHasNoTaskAndNoBar() {
        this.online.add(this.player);

        this.service.reconcile();

        assertTrue(this.ticker.tasks.isEmpty(), "nothing shown is the default");
        assertFalse(this.service.isLive(this.uuid));
    }

    private BarService newService() {
        return new BarService(
            BarsConfig.defaults(),
            new BarPreferences(new BarStore(this.storeFile, this.warnings::add).load()),
            new BarStore(this.storeFile, this.warnings::add),
            this.ticker,
            this.renderer,
            new LinkedHashMap<>(this.metrics),
            () -> this.online,
            this.warnings::add,
            null
        );
    }

    private static final class ProbeMetric implements BarMetric {

        private static final Map<String, String> VALUES = Map.ofEntries(
            Map.entry("used", "1.0"),
            Map.entry("max", "2.0"),
            Map.entry("pct", "50"),
            Map.entry("tps", "20.0"),
            Map.entry("region", "0,0"),
            Map.entry("window", "1m"),
            Map.entry("mspt", "10.0"),
            Map.entry("badge", "ms"),
            Map.entry("online", "1"),
            Map.entry("world", "world"),
            Map.entry("time", "06:00"),
            Map.entry("cycle", "0"),
            Map.entry("weather", "clear"),
            Map.entry("coords", "0, 64, 0")
        );

        private final BarId bar;
        private final List<Player> reads = new ArrayList<>();
        private boolean outsideTask;
        private boolean failAlso;

        private ProbeMetric(final BarId bar) {
            this.bar = bar;
        }

        @Override
        public BarId bar() {
            return this.bar;
        }

        @Override
        public BarReading read(final Player who) {
            this.reads.add(who);
            this.outsideTask |= !RecordingTicker.currentlyInTask;
            if (this.failAlso) {
                throw new IllegalStateException("boom");
            }
            return new BarReading(0.5d, BarHealth.GOOD, VALUES);
        }
    }

    private static final class RecordingTicker implements BarTicker {

        private static boolean currentlyInTask;

        private final List<Task> tasks = new ArrayList<>();

        @Override
        public void run(final Player who, final Runnable task) {
            this.execute(task);
        }

        @Override
        public TickHandle repeat(final Player who, final long periodTicks, final Runnable task) {
            final Task registered = new Task(this, periodTicks, task);
            this.tasks.add(registered);
            return registered;
        }

        private void execute(final Runnable task) {
            final boolean previous = currentlyInTask;
            currentlyInTask = true;
            try {
                task.run();
            } finally {
                currentlyInTask = previous;
            }
        }

        private static final class Task implements TickHandle {

            private final RecordingTicker owner;
            private final long periodTicks;
            private final Runnable body;
            private boolean cancelled;

            private Task(final RecordingTicker owner, final long periodTicks, final Runnable body) {
                this.owner = owner;
                this.periodTicks = periodTicks;
                this.body = body;
            }

            private long periodTicks() {
                return this.periodTicks;
            }

            private boolean cancelled() {
                return this.cancelled;
            }

            private void fire() {
                if (!this.cancelled) {
                    this.owner.execute(this.body);
                }
            }

            @Override
            public void cancel() {
                this.cancelled = true;
            }
        }
    }
}
