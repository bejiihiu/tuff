package kz.bejiihiu.tuff.parity;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * One side of a differential run: the thread a pipeline stage executes on.
 *
 * <p>A parity claim is only worth something when the candidate runs where it runs in production. The
 * two lanes below are those two places and nothing else: the region lane executes the body on the
 * calling thread, the worker lane executes it on a pool thread and hands the result back. A pipeline
 * that reads state it was not given, or that only works because everything happens on one thread,
 * fails here instead of in a live region.
 *
 * <p>Waits are always bounded. A lane that gives up reports it as a failure of the case, which is
 * still a mismatch and still lands in the report; no parity check waits forever.
 */
public interface Lane {

    /**
     * Returns a name for the report.
     *
     * @return the lane name, for example {@code region} or {@code worker}
     */
    String name();

    /**
     * Runs the body on this lane and returns its result.
     *
     * @param body work to execute
     * @param <T>  type of the result
     * @return the result the body produced
     * @throws Exception whatever the body threw, or the lane's own timeout / rejection
     */
    <T> T call(Callable<T> body) throws Exception;

    /**
     * Factory for the two lanes a differential run needs.
     *
     * <p>Static so a feature does not have to write its own thread plumbing, and so every gate in the
     * repo waits the same way.
     */
    final class Lanes {

        /**
         * How long a worker lane waits for one body before it calls the case a failure.
         *
         * <p>Ten seconds is far above any diff a parity gate produces and far below a hang that would
         * eat the whole test run.
         */
        private static final long DEFAULT_TIMEOUT_SECONDS = 10L;

        private Lanes() {
        }

        /**
         * Creates the region side: the body runs on the calling thread, exactly like a region tick.
         *
         * @return the inline lane
         */
        public static Lane region() {
            return new Inline("region");
        }

        /**
         * Creates a worker side over a fresh single-thread pool.
         *
         * <p>The pool is created with a daemon thread, so a failing test cannot keep the JVM alive, and
         * it is closed by {@link #close()}. One thread on purpose: the candidate has to observe the
         * same "everything happens in order on one worker" property a compute worker does.
         *
         * @param threadName name of the worker thread
         * @return the worker lane, to be closed by the caller
         */
        public static WorkerLane worker(final String threadName) {
            return new WorkerLane(threadName, DEFAULT_TIMEOUT_SECONDS);
        }

        /**
         * Creates a worker side over a fresh single-thread pool with an explicit wait bound.
         *
         * @param threadName     name of the worker thread
         * @param timeoutSeconds how long one body may take before the case fails
         * @return the worker lane, to be closed by the caller
         */
        public static WorkerLane worker(final String threadName, final long timeoutSeconds) {
            return new WorkerLane(threadName, timeoutSeconds);
        }
    }

    /**
     * The calling thread, named so the report can say which side ran.
     */
    final class Inline implements Lane {

        private final String name;

        private Inline(final String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return this.name;
        }

        @Override
        public <T> T call(final Callable<T> body) throws Exception {
            return body.call();
        }
    }

    /**
     * A single-thread pool with a bounded wait, standing in for a compute worker.
     *
     * <p>Owns its executor: {@link #close()} shuts the pool down, so a test that forgets to close it
     * still cannot leak a non-daemon thread.
     */
    final class WorkerLane implements Lane, AutoCloseable {

        private final String name;
        private final long timeoutSeconds;
        private final ExecutorService executor;
        private volatile @Nullable Thread observed;

        private WorkerLane(final String name, final long timeoutSeconds) {
            this.name = name;
            this.timeoutSeconds = timeoutSeconds;
            this.executor = Executors.newSingleThreadExecutor(namedDaemon(name));
        }

        /**
         * Returns the thread the last body ran on.
         *
         * <p>Lets a test assert that the candidate really executed somewhere else instead of trusting
         * that the lane was used.
         *
         * @return the worker thread, or {@code null} before the first call
         */
        public @Nullable Thread observed() {
            return this.observed;
        }

        @Override
        public String name() {
            return this.name;
        }

        @Override
        public <T> T call(final Callable<T> body) throws Exception {
            try {
                return this.executor.submit(() -> {
                    this.observed = Thread.currentThread();
                    return body.call();
                }).get(this.timeoutSeconds, TimeUnit.SECONDS);
            } catch (final ExecutionException failure) {
                final @Nullable Throwable cause = failure.getCause();
                if (cause instanceof Exception exception) {
                    throw exception;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw failure;
            } catch (final TimeoutException timeout) {
                throw new IllegalStateException(
                    "the " + this.name + " lane did not finish within " + this.timeoutSeconds + " s",
                    timeout
                );
            }
        }

        @Override
        public void close() {
            this.executor.shutdownNow();
        }

        private static ThreadFactory namedDaemon(final String threadName) {
            final AtomicInteger counter = new AtomicInteger();
            return task -> {
                final Thread thread = new Thread(task, threadName + '-' + counter.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            };
        }
    }
}
