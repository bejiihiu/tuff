package kz.bejiihiu.tuff.bstats;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;

/**
 * Schedules and performs the submissions.
 *
 * <p>The thread is a daemon, the first request is minutes away and the cadence is the one bStats
 * asks for, so starting reporting never delays the boot. A submission that fails - no network, DNS
 * broken, backend hiccup - is logged at most once and otherwise dropped: nothing here may throw
 * into the server or block the shutdown.
 */
@NullMarked
final class BstatsReporter implements AutoCloseable {

    static final String THREAD_NAME = "Tuff bStats";

    private static final long FIRST_DELAY_MINUTES = 3;
    private static final long FIRST_DELAY_JITTER_MINUTES = 3;
    private static final long SECOND_DELAY_JITTER_MINUTES = 30;
    private static final long PERIOD_MINUTES = 30;

    private final BstatsTransport transport;
    private final URI endpoint;
    private final Duration timeout;
    private final Supplier<String> body;
    private final BooleanSupplier serverRunning;
    private final Consumer<String> warnings;
    private final Set<String> warned = ConcurrentHashMap.newKeySet();
    private final ScheduledThreadPoolExecutor scheduler;
    private volatile boolean closed;

    BstatsReporter(final BstatsTransport transport, final URI endpoint, final Duration timeout,
                   final Supplier<String> body, final BooleanSupplier serverRunning,
                   final Consumer<String> warnings) {
        this.transport = transport;
        this.endpoint = endpoint;
        this.timeout = timeout;
        this.body = body;
        this.serverRunning = serverRunning;
        this.warnings = warnings;
        this.scheduler = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name(THREAD_NAME).factory());
        // a delayed submission that has not run yet is worthless once we are closed
        this.scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    /**
     * Arms the timer. The delays are the ones bStats asks every implementation for, they are not a
     * tuning knob.
     */
    void start() {
        final ThreadLocalRandom random = ThreadLocalRandom.current();
        final long firstDelay = TimeUnit.MINUTES.toMillis(FIRST_DELAY_MINUTES + random.nextLong(FIRST_DELAY_JITTER_MINUTES));
        final long secondDelay = TimeUnit.MINUTES.toMillis(random.nextLong(SECOND_DELAY_JITTER_MINUTES));
        this.scheduler.schedule(this::submit, firstDelay, TimeUnit.MILLISECONDS);
        this.scheduler.scheduleAtFixedRate(this::submit, firstDelay + secondDelay,
            TimeUnit.MINUTES.toMillis(PERIOD_MINUTES), TimeUnit.MILLISECONDS);
    }

    /**
     * One submission attempt. Never throws; a stopped server or a closed reporter means no request.
     */
    void submit() {
        if (this.closed || !this.serverRunning.getAsBoolean()) {
            return;
        }
        try {
            this.transport.post(this.endpoint, this.body.get(), this.timeout);
        } catch (final IOException | RuntimeException ex) {
            this.warnOnce("submit", "Could not submit Tuff bStats metrics: " + ex.getMessage());
        }
    }

    @Override
    public void close() {
        this.closed = true;
        this.scheduler.shutdownNow();
    }

    private void warnOnce(final String key, final String message) {
        if (this.warned.add(key)) {
            this.warnings.accept(message);
        }
    }
}
