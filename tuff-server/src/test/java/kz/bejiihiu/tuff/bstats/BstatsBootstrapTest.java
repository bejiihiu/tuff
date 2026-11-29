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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The decision table of starting reporting, against temp files and a fake transport: nothing is
 * created without an id, an id submits a Tuff payload, and no failure escapes.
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
        assertTrue(threadCount() == 0, "no reporting thread may exist");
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
    void anInvalidIdIsLoggedOnceAndDisablesReporting() throws IOException {
        final Path tuff = this.writeTuff("bstats:\n  plugin-id: not-a-number\n");
        final AtomicInteger transports = new AtomicInteger();

        final Optional<BstatsReporter> started = this.start(tuff, () -> {
            transports.incrementAndGet();
            return FakeBstatsTransport.capturing();
        });

        assertTrue(started.isEmpty());
        assertEquals(0, transports.get());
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
    }

    private Optional<BstatsReporter> start(final Path tuff, final java.util.function.Supplier<BstatsTransport> transports) {
        return BstatsBootstrap.start(
            tuff,
            this.directory.resolve("bStats").resolve("config.yml"),
            transports,
            () -> PROFILE,
            () -> 3,
            () -> true,
            () -> true,
            this.warnings::add
        );
    }

    private Path writeTuff(final String yaml) throws IOException {
        final Path file = this.directory.resolve("tuff.yml");
        Files.writeString(file, yaml);
        return file;
    }

    private static long threadCount() {
        return Thread.getAllStackTraces().keySet().stream()
            .filter(thread -> BstatsReporter.THREAD_NAME.equals(thread.getName()))
            .count();
    }
}
