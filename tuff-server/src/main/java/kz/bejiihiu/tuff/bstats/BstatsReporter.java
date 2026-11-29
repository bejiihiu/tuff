package kz.bejiihiu.tuff.bstats;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Schedules and performs the submissions.
 *
 * <p>The thread comes from the thread layer's {@code service} pool, like every other server service:
 * a timer built by hand would be invisible to the registry and would show up as an unknown thread in
 * every report. It is a daemon, the first request is minutes away and the cadence is the one bStats
 * asks for, so starting reporting never delays the boot.
 *
 * <p>A submission that fails - no network, DNS broken, backend hiccup - is logged at most once and
 * otherwise dropped: nothing here may throw into the server or block the shutdown.
 */
@NullMarked
final class BstatsReporter implements AutoCloseable {

    static final String THREAD_NAME = "Tuff bStats";

    private static final long FIRST_DELAY_MINUTES = 3;
    private static final long FIRST_DELAY_JITTER_MINUTES = 3;
    private static final long PERIOD_MINUTES = 30;

    private final BstatsTransport transport;
    private final URI endpoint;
    private final Duration timeout;
    private final Supplier<String> body;
    private final BooleanSupplier serverRunning;
    private final Consumer<String> failures;
    private final Consumer<String> problems;
    private final BstatsThreads threads;
    private final Thread.UncaughtExceptionHandler failure;
    private final Set<String> warned = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;
    private volatile @Nullable Thread timer;

    BstatsReporter(final BstatsTransport transport, final URI endpoint, final Duration timeout,
                   final Supplier<String> body, final BooleanSupplier serverRunning,
                   final Consumer<String> failures, final Consumer<String> problems,
                   final BstatsThreads threads) {
        this.transport = transport;
        this.endpoint = endpoint;
        this.timeout = timeout;
        this.body = body;
        this.serverRunning = serverRunning;
        // failures are the operator's choice (logFailedRequests); a timer that never started is not a
        // failed request, so it always reaches the log
        this.failures = failures;
        this.problems = problems;
        this.threads = threads;
        this.failure = (thread, error) ->
            this.problemOnce("thread-failure", "Tuff bStats reporting stopped: " + error.getMessage());
    }

    /**
     * Arms the timer on a thread from the service pool.
     *
     * <p>The delays are the ones bStats asks every implementation for, they are not a tuning knob. A
     * refused thread leaves reporting off with one line: without the layer there is no accounted thread
     * to run on, and an unaccounted one is what the registry exists to prevent.
     */
    void start() {
        final Thread created = this.threads.create(THREAD_NAME, this::loop, this.failure);
        if (created == null) {
            // no accounted thread means no schedule at all, so the reporter disables itself: a caller
            // that keeps the instance cannot submit by hand either
            this.closed = true;
            this.problemOnce("thread", "Could not start Tuff bStats reporting: the thread layer has no service thread");
            return;
        }
        this.timer = created;
        created.start();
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
            if (this.warned.add("submit")) {
                this.failures.accept("Could not submit Tuff bStats metrics: " + ex.getMessage());
            }
        }
    }

    /**
     * Stops the timer for good.
     *
     * <p>Idempotent: the flag is the only state that matters, so a second close (the shutdown hook
     * followed by a {@code /restart}, for example) is a no-op. After this call {@link #submit()} never
     * sends anything again.
     */
    @Override
    public void close() {
        this.closed = true;
        final Thread current = this.timer;
        if (current != null) {
            // the loop sleeps for minutes between submissions; the interrupt is what ends that wait
            current.interrupt();
        }
    }

    /**
     * The timer itself: wait, submit, repeat.
     *
     * <p>Sleep is the schedule here, not a synchronisation primitive - the thread owns nothing but its
     * own clock, so a wait that is interrupted just means "stop".
     */
    private void loop() {
        if (!this.await(TimeUnit.MINUTES.toMillis(
            FIRST_DELAY_MINUTES + ThreadLocalRandom.current().nextLong(FIRST_DELAY_JITTER_MINUTES)
        ))) {
            return;
        }
        while (!this.closed) {
            this.submit();
            if (!this.await(TimeUnit.MINUTES.toMillis(PERIOD_MINUTES))) {
                return;
            }
        }
    }

    /**
     * Waits for the next submission slot.
     *
     * @param millis how long to wait
     * @return {@code false} when the reporter was closed or the wait was interrupted
     */
    private boolean await(final long millis) {
        if (this.closed) {
            return false;
        }
        try {
            Thread.sleep(millis);
            return !this.closed;
        } catch (InterruptedException _) {
            return false;
        }
    }

    private void problemOnce(final String key, final String message) {
        if (this.warned.add(key)) {
            this.problems.accept(message);
        }
    }
}
