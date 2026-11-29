package kz.bejiihiu.tuff.threads.kairos;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import kz.bejiihiu.tuff.threads.config.ThreadsConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Kairos starts from the scheduler selection alone.
 *
 * <p>There is no second switch to forget: {@code config/paper-global.yml} is what builds the region
 * scheduler, and the Kairos fund is started by that scheduler and by nothing else. The tests pin both
 * halves: a fund starts with no gate left armed, and the tuff file that names Kairos needs no extra
 * key.
 */
@Timeout(120)
class KairosGateTest {

    @TempDir
    Path directory;

    @AfterEach
    void reset() {
        KairosGate.disarm();
    }

    @Test
    void aFundStartsWithoutAnyOptIn() throws InterruptedException {
        KairosGate.disarm();
        final RecordingThreadFactory threads = new RecordingThreadFactory();
        final KairosScheduler scheduler = new KairosScheduler(2, threads, tick -> 0L);
        try {
            scheduler.start();
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while (scheduler.getAliveThreads().length != 2) {
                if (System.nanoTime() - deadline >= 0L) {
                    throw new AssertionError("the fund did not start its threads");
                }
                Thread.sleep(1L);
            }
        } finally {
            scheduler.halt();
            assertTrue(scheduler.join(5_000L));
        }
        assertFalse(threads.anyAlive());
    }

    @Test
    void theRetiredFlagCannotHoldKairosBack() throws IOException {
        final Path file = this.directory.resolve("tuff.yml");

        Files.writeString(file, """
            thread-management:
              region-execution:
                kairos-unstable: false
                kairos:
                  catch-up:
                    cap-ticks: 2
            """, StandardCharsets.UTF_8);
        final ThreadsConfig.ThreadsLoadResult selected = new ThreadsConfig(file).load();
        assertTrue(selected.problems().isEmpty(), () -> "a retired key is not a problem: " + selected.problems());
        assertTrue(selected.settings().regionExecution().kairosUnstable(),
            "the removed switch cannot report an off state");
        assertEquals(2, KairosGate.kernel().catchUpCapTicks(),
            "the Kairos block is read whether or not the old flag is present");
    }
}
