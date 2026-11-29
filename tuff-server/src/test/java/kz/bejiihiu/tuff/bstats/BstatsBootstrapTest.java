package kz.bejiihiu.tuff.bstats;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The decision table of starting reporting, against temp files, a fake transport and a recorded thread
 * source: nothing is created without an id, an id submits a Tuff payload, and no failure escapes.
 */
@Timeout(15)
class BstatsBootstrapTest {

    private static final BstatsPayload.Profile PROFILE = new BstatsPayload.Profile(
        "26.3.build.42",
        "1.21.9",
        "Tuff version 26.3.build.42 (MC: 1.21.9)",
        "Tuff",
        "25",
        "Linux",
        "amd64",
        "6.8.0",
        16
    );

    @TempDir
    Path directory;

    private final List<String> warnings = new ArrayList<>();

    private final RecordingThreads threads = new RecordingThreads();

    @Test
    void anIdOfZeroCreatesNothingAtAll() throws IOException {
        final Path tuff = this.writeTuff("bstats:\n  plugin-id: 0\n");
        final AtomicInteger transports = new AtomicInteger();

        final Optional<BstatsReporter> started = this.start(tuff, () -> {
            transports.incrementAndGet();
            return FakeBstatsTransport.capturing();
        });

        assertTrue(started.isEmpty());
        assertEquals(0, transports.get(), "no transport may be built when reporting is off");
        assertFalse(Files.exists(this.directory.resolve("bStats")), "no bStats folder may be created");
        assertEquals(0, this.threads.created(), "no timer thread may be created when reporting is off");
        assertTrue(this.warnings.isEmpty(), "the default is not worth a log line");
    }

    @Test
    void anIdSubmitsAPayloadThatCarriesTheTuffName() throws IOException {
        final Path tuff = this.writeTuff("bstats:\n  plugin-id: 19904\n");
        final FakeBstatsTransport transport = FakeBstatsTransport.capturing();

        final BstatsReporter reporter = this.start(tuff, () -> transport).orElseThrow();
        try {
            reporter.submit();
        } finally {
            reporter.close();
        }

        assertEquals(1, transport.submissions());
        final JsonObject json = JsonParser.parseString(transport.lastBody()).getAsJsonObject();
        assertEquals(19904, json.getAsJsonObject("service").get("id").getAsInt());
        assertEquals("Tuff", json.get("bukkitName").getAsString());
        assertEquals("26.3.build.42", json.getAsJsonObject("service").get("pluginVersion").getAsString());
    }

    @Test
    void theTimerComesFromTheThreadLayerAndKeepsItsName() throws IOException {
        final Path tuff = this.writeTuff("bstats:\n  plugin-id: 19904\n");

        final BstatsReporter reporter = this.start(tuff, FakeBstatsTransport::capturing).orElseThrow();
        try {
            assertEquals(1, this.threads.created(), "one timer, created through the seam");
            final Thread timer = this.threads.last();
            assertNotNull(timer, "the reporter must have started a timer");
            assertTrue(timer.isDaemon(), "a reporting timer must never keep the JVM alive");
            assertEquals(BstatsReporter.THREAD_NAME, timer.getName());
        } finally {
            reporter.close();
        }
    }

    @Test
    void aRefusedTimerLeavesReportingOffWithOneLine() throws IOException {
        final Path tuff = this.writeTuff("bstats:\n  plugin-id: 19904\n");
        this.threads.refuse();
        final FakeBstatsTransport transport = FakeBstatsTransport.capturing();

        final BstatsReporter reporter = this.start(tuff, () -> transport).orElseThrow();
        try {
            assertEquals(1, this.threads.created(), "the seam was asked once");
            assertEquals(1, this.warnings.size(), "a missing thread layer is one line, not a loop");
            assertTrue(this.warnings.getFirst().contains("service thread"));
            reporter.submit();
            assertEquals(0, transport.submissions(),
                "no thread, no schedule: the reporter has to disable submission, not just skip the timer");
        } finally {
            reporter.close();
        }
    }

    @Test
    void theShutdownHookStopsTheOneTimerAndIsIdempotent() throws IOException, InterruptedException {
        final Path tuff = this.writeTuff("bstats:\n  plugin-id: 19904\n");

        assertTrue(BstatsBootstrap.running() == null, "nothing is running before the start");
        final BstatsReporter started = BstatsBootstrap.startOnce(
            tuff,
            this.directory.resolve("bStats").resolve("config.yml"),
            FakeBstatsTransport::capturing,
            () -> PROFILE,
            () -> 3,
            () -> true,
            () -> true,
            this.threads,
            this.warnings::add
        ).orElseThrow();
        final Thread timer = this.threads.last();
        assertNotNull(timer, "the start must have armed a timer");
        assertSame(started, BstatsBootstrap.running());

        BstatsBootstrap.stop();
        timer.join(2_000L);
        assertFalse(timer.isAlive(), "the shutdown hook has to end the timer, not leave it sleeping");
        assertTrue(BstatsBootstrap.running() == null, "the stopped reporter is not published any more");

        BstatsBootstrap.stop();
        BstatsBootstrap.stop();
        assertEquals(1, this.threads.created(), "a second stop must not build or touch anything");
    }

    @Test
    void aRestartAfterStopGetsAFreshTimerAndLeavesNoThreadBehind() throws IOException, InterruptedException {
        final Path tuff = this.writeTuff("bstats:\n  plugin-id: 19904\n");

        final BstatsReporter first = this.startOnce(tuff).orElseThrow();
        final Thread firstTimer = this.threads.last();
        BstatsBootstrap.stop();
        firstTimer.join(2_000L);
        assertFalse(firstTimer.isAlive(), "the stopped timer is gone before the next one starts");

        final BstatsReporter second = this.startOnce(tuff).orElseThrow();
        try {
            assertNotSame(first, second, "a restart builds a fresh reporter, not a resurrected one");
            assertEquals(2, this.threads.created(), "one timer per start, none reused");
            assertEquals(1, this.threadsAliveWithTheTimerName(), "exactly one reporting thread survives the restart");
        } finally {
            BstatsBootstrap.stop();
        }
        this.threads.last().join(2_000L);
        assertEquals(0, this.threadsAliveWithTheTimerName(), "the stop after the restart leaves no timer behind");
    }

    private Optional<BstatsReporter> startOnce(final Path tuff) {
        return BstatsBootstrap.startOnce(
            tuff,
            this.directory.resolve("bStats").resolve("config.yml"),
            FakeBstatsTransport::capturing,
            () -> PROFILE,
            () -> 3,
            () -> true,
            () -> true,
            this.threads,
            this.warnings::add
        );
    }

    private int threadsAliveWithTheTimerName() {
        final ThreadGroup root = Thread.currentThread().getThreadGroup();
        final Thread[] buffer = new Thread[Math.max(16, root.activeCount() * 2)];
        final int count = root.enumerate(buffer, true);
        int alive = 0;
        for (int index = 0; index < count; index++) {
            if (buffer[index].isAlive() && BstatsReporter.THREAD_NAME.equals(buffer[index].getName())) {
                alive++;
            }
        }
        return alive;
    }

    @Test
    void anInvalidIdIsLoggedOnceAndDisablesReporting() throws IOException {
        final Path tuff = this.writeTuff("bstats:\n  plugin-id: not-a-number\n");
        final AtomicInteger transports = new AtomicInteger();

        final Optional<BstatsReporter> started = this.start(tuff, () -> {
            transports.incrementAndGet();
            return FakeBstatsTransport.capturing();
        });

        assertTrue(started.isEmpty());
        assertEquals(0, transports.get());
        assertEquals(0, this.threads.created());
        assertEquals(1, this.warnings.size(), "a broken id must be reported exactly once");
        assertTrue(this.warnings.getFirst().contains("bstats.plugin-id"));
    }

    @Test
    void aDeadNetworkNeverThrows() throws IOException {
        final Path tuff = this.writeTuff("bstats:\n  plugin-id: 19904\n");
        final Path shared = this.directory.resolve("bStats").resolve("config.yml");
        Files.createDirectories(shared.getParent());
        Files.writeString(shared, "enabled: true\nlogFailedRequests: true\n"
            + "serverUuid: 8b7b1c8e-6d8a-4d33-9c29-3f2b3b6e1d5a\n");
        final FakeBstatsTransport transport = FakeBstatsTransport.failing(new SocketTimeoutException("read timed out"));

        final BstatsReporter reporter = this.start(tuff, () -> transport).orElseThrow();
        try {
            reporter.submit();
            reporter.submit();
        } finally {
            reporter.close();
        }

        assertEquals(1, this.warnings.size(), "the same failure is logged once, not every thirty minutes");
        assertTrue(this.warnings.getFirst().contains("Could not submit Tuff bStats metrics"));
    }

    @Test
    void theSharedBstatsOptOutStopsAnEnabledId() throws IOException {
        final Path tuff = this.writeTuff("bstats:\n  plugin-id: 19904\n");
        final Path shared = this.directory.resolve("bStats").resolve("config.yml");
        Files.createDirectories(shared.getParent());
        Files.writeString(shared, "enabled: false\nserverUuid: 8b7b1c8e-6d8a-4d33-9c29-3f2b3b6e1d5a\n");
        final AtomicInteger transports = new AtomicInteger();

        final Optional<BstatsReporter> started = this.start(tuff, () -> {
            transports.incrementAndGet();
            return FakeBstatsTransport.capturing();
        });

        assertTrue(started.isEmpty());
        assertEquals(0, transports.get());
        assertEquals(0, this.threads.created());
    }

    private Optional<BstatsReporter> start(final Path tuff, final Supplier<BstatsTransport> transports) {
        return BstatsBootstrap.start(
            tuff,
            this.directory.resolve("bStats").resolve("config.yml"),
            transports,
            () -> PROFILE,
            () -> 3,
            () -> true,
            () -> true,
            this.threads,
            this.warnings::add
        );
    }

    private Path writeTuff(final String yaml) throws IOException {
        final Path file = this.directory.resolve("tuff.yml");
        Files.writeString(file, yaml);
        return file;
    }

    /**
     * Stand-in for the thread layer's service pool: counts the asks and hands back a daemon thread the
     * test can inspect.
     */
    private static final class RecordingThreads implements BstatsThreads {

        private final AtomicInteger created = new AtomicInteger();
        private volatile boolean refuse;
        private volatile @Nullable Thread last;

        void refuse() {
            this.refuse = true;
        }

        int created() {
            return this.created.get();
        }

        @Nullable Thread last() {
            return this.last;
        }

        @Override
        public @Nullable Thread create(
            final String name,
            final Runnable body,
            final Thread.UncaughtExceptionHandler failure
        ) {
            this.created.incrementAndGet();
            if (this.refuse) {
                return null;
            }
            final Thread thread = new Thread(body, name);
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler(failure);
            this.last = thread;
            return thread;
        }
    }
}
