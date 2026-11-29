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
 * The tick level keys of the Kairos block, read from a real file.
 *
 * <p>{@code config/tuff.yml} is read once at startup, long before the region scheduler starts, so the
 * values have to survive that window in the settings holder. This test writes the section, loads it
 * with the real reader and checks what the scheduler would find when its turn comes; bad input must be
 * reported and leave the stock behaviour in place rather than crash the start.
 */
@Timeout(120)
class KairosConfigTest {

    @AfterEach
    void forgetTheGateAnswer() {
        KairosGate.disarm();
    }

    @Test
    void theReaderPublishesEveryTickLevelKey(@TempDir final Path directory) throws IOException {
        final ThreadsConfig.ThreadsLoadResult result = load(directory, """
            thread-management:
              region-execution:
                scheduler: kairos
                kairos-unstable: true
                kairos:
                  catch-up:
                    cap-ticks: 4
                    budget-millis: 75
                  steal:
                    threshold-millis: 9
                  affinity:
                    local-queue-size: 3
                  lease:
                    timeout-seconds: 2
            """);

        assertTrue(result.problems().isEmpty(), () -> "unexpected problems: " + result.problems());
        assertEquals(new KairosKernel(4, 75, 3, 9, 2_000), KairosGate.kernel());
        assertTrue(KairosGate.kernel().catchUp());
    }

    @Test
    void aRejectedFundLimitDoesNotPublishTheTickKnobs(@TempDir final Path directory) throws IOException {
        final ThreadsConfig.ThreadsLoadResult result = load(directory, """
            thread-management:
              region-execution:
                kairos:
                  keep-alive-seconds: 0
                  catch-up:
                    cap-ticks: 4
                    budget-millis: 75
                  idle-work:
                    slice-millis: 3
            """);

        // the section is one unit: the fund limits were rejected, so not even the readable half may
        // reach the scheduler and mix with the old limits
        assertEquals(KairosKernel.defaults(), KairosGate.kernel(),
            "a rejected kairos section must not publish the tick knobs either");
        assertEquals(KairosIdleWork.defaults(), KairosGate.idleWork(), "the idle knobs travel with the same section");
        assertTrue(
            result.problems().stream().anyMatch(problem ->
                problem.key().equals("thread-management.region-execution.kairos")
                    && problem.detail().contains("keepAliveSeconds")),
            () -> "the rejected half has to be named: " + result.problems()
        );
    }

    @Test
    void anUnreadableValueKeepsTheStockBehaviourAndIsReported(@TempDir final Path directory) throws IOException {
        final ThreadsConfig.ThreadsLoadResult result = load(directory, """
            thread-management:
              region-execution:
                kairos:
                  catch-up:
                    cap-ticks: 0
                    budget-millis: not a number
            """);

        assertEquals(KairosKernel.defaults(), KairosGate.kernel(), "one bad number must not enable anything");
        assertFalse(result.problems().isEmpty(), "the operator has to be told");
        assertTrue(
            result.problems().stream().anyMatch(problem -> problem.toString().contains("budget-millis")),
            () -> "the unreadable key must be named: " + result.problems()
        );
    }

    @Test
    void anAbsentKairosBlockLeavesThePortsOwnDefaults(@TempDir final Path directory) throws IOException {
        final ThreadsConfig.ThreadsLoadResult result = load(directory, """
            thread-management:
              enabled: true
            """);

        assertEquals(KairosKernel.defaults(), KairosGate.kernel());
        assertTrue(KairosGate.kernel().catchUpBudgetMillis() > 0);
        assertTrue(KairosGate.kernel().affinity(), "the shipped defaults keep the soft affinity queue");
        assertEquals(KairosIdleWork.defaults(), KairosGate.idleWork(), "idle work defaults to the shipped path");
        assertTrue(result.problems().isEmpty(), () -> "unexpected problems: " + result.problems());
    }

    @Test
    void theReaderPublishesTheIdleWorkBlock(@TempDir final Path directory) throws IOException {
        final ThreadsConfig.ThreadsLoadResult result = load(directory, """
            thread-management:
              region-execution:
                kairos:
                  idle-work:
                    enabled: true
                    mid-tick: true
                    utmi-jobs: true
                    slice-millis: 3
                    max-added-lag-millis: 9
                    max-share-percent: 40
            """);

        assertTrue(result.problems().isEmpty(), () -> "unexpected problems: " + result.problems());
        final KairosIdleWork idle = KairosGate.idleWork();
        assertEquals(new KairosIdleWork(3, 9, 40), idle);
        assertEquals(TimeUnit.MILLISECONDS.toNanos(3L), idle.sliceNanos());
        assertEquals(TimeUnit.MILLISECONDS.toNanos(9L), idle.maxAddedLagNanos());
    }

    @Test
    void anUnreadableIdleWorkValueFallsBackToTheShippedPath(@TempDir final Path directory) throws IOException {
        final ThreadsConfig.ThreadsLoadResult result = load(directory, """
            thread-management:
              region-execution:
                kairos:
                  idle-work:
                    enabled: true
                    mid-tick: true
                    slice-millis: 0
            """);

        assertEquals(KairosIdleWork.defaults(), KairosGate.idleWork(), "one bad number keeps the shipped path");
        assertTrue(
            result.problems().stream().anyMatch(problem -> problem.toString().contains("idle-work")),
            () -> "the unreadable key must be named: " + result.problems()
        );
    }

    @Test
    void anOutOfRangeValueIsReportedPerKeyAndDoesNotLeakIntoAnother(@TempDir final Path directory) throws IOException {
        final ThreadsConfig.ThreadsLoadResult result = load(directory, """
            thread-management:
              region-execution:
                kairos:
                  catch-up:
                    cap-ticks: 2_000_000
                    budget-millis: 75
                  steal:
                    threshold-millis: 60_000
                  affinity:
                    local-queue-size: 400
                  lease:
                    timeout-seconds: 4_000
            """);

        assertFalse(result.problems().isEmpty(), "every bad value must be reported");
        for (final String key : new String[] {"cap-ticks", "threshold-millis", "local-queue-size", "timeout-seconds"}) {
            assertTrue(
                result.problems().stream().anyMatch(problem -> problem.toString().contains(key)),
                () -> "the out of range key must be named: " + key + " in " + result.problems()
            );
        }
        assertEquals(new KairosKernel(4, 75, 256, 3, 0), KairosGate.kernel(),
            "each bad value falls back to its own default, the valid neighbours stay");
    }

    @Test
    void theDocumentedUpperBoundsAreAccepted(@TempDir final Path directory) throws IOException {
        final ThreadsConfig.ThreadsLoadResult result = load(directory, """
            thread-management:
              region-execution:
                kairos:
                  catch-up:
                    cap-ticks: 64
                  steal:
                    threshold-millis: 1_000
                  affinity:
                    local-queue-size: 256
                  lease:
                    timeout-seconds: 3_600
            """);

        assertTrue(result.problems().isEmpty(), () -> "unexpected problems: " + result.problems());
        assertEquals(new KairosKernel(64, 50, 256, 1_000, 3_600_000), KairosGate.kernel());
    }

    @Test
    void aHugeLeaseTimeoutDoesNotResetTheOtherKeys(@TempDir final Path directory) throws IOException {
        final ThreadsConfig.ThreadsLoadResult result = load(directory, """
            thread-management:
              region-execution:
                kairos:
                  catch-up:
                    cap-ticks: 3
                  affinity:
                    local-queue-size: 4
                  lease:
                    timeout-seconds: 2_147_483
            """);

        final KairosKernel kernel = KairosGate.kernel();
        assertEquals(3, kernel.catchUpCapTicks(), "one bad lease value must not disable catch-up");
        assertEquals(4, kernel.affinityQueueSize(), "one bad lease value must not disable affinity");
        assertEquals(0L, kernel.leaseTimeoutMillis(), "the lease falls back to accounting only");
        assertTrue(
            result.problems().stream().anyMatch(problem -> problem.toString().contains("timeout-seconds")),
            () -> "the lease key must be named: " + result.problems()
        );
    }

    private static ThreadsConfig.ThreadsLoadResult load(final Path directory, final String yaml) throws IOException {
        final Path file = directory.resolve("tuff.yml");
        Files.writeString(file, yaml, StandardCharsets.UTF_8);
        return new ThreadsConfig(file).load();
    }
}
