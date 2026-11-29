package kz.bejiihiu.tuff.async.loot;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * Per container state of the offloaded unpack.
 *
 * <p>One instance belongs to one loot container for as long as it is reachable. It carries the two
 * things the path needs to stay exactly once: the generation of the submission that is currently in
 * flight, and the finished roll waiting for the next access. A roll computed for a generation the
 * container has already left is dropped by the worker's completion, not by the region, so a
 * container nobody touches again cannot keep a result alive.
 *
 * <p>Threading: everything except {@link #publish} runs on the region thread that owns the
 * container, so the plain fields need no synchronisation. {@link #publish} runs on a completion
 * thread and only reads two volatiles and decrements the in-flight counter.
 */
public final class LootUnpackState {

    private final AtomicInteger inFlight = new AtomicInteger();

    private volatile @Nullable LootRoll pending;

    private volatile @Nullable CompletableFuture<LootRoll> future;

    private volatile long generation;

    private volatile boolean failed;

    private boolean entered;

    /**
     * Creates the state of one container.
     */
    public LootUnpackState() {
    }

    /**
     * Marks that this call is already inside the unpack of this container.
     *
     * <p>The snapshot and the placement read and write the container through its own accessors, and
     * every one of those calls the unpack again. The outer call owns the unpack, so the nested call
     * has to do nothing at all - neither unpack nor fall through to the vanilla body.
     *
     * @return {@code true} when the caller now owns the unpack
     */
    boolean enter() {
        if (this.entered) {
            return false;
        }
        this.entered = true;
        return true;
    }

    /**
     * Releases the ownership taken by {@link #enter}.
     */
    void exit() {
        this.entered = false;
    }

    /**
     * Reports whether a roll of this container is being computed or waiting to be applied.
     *
     * @return {@code true} when a second access must not start another roll
     */
    boolean busy() {
        return this.pending != null || this.inFlight.get() > 0;
    }

    /**
     * Returns the generation of the current submission.
     *
     * @return the generation counter, only meaningful on the region thread
     */
    long generation() {
        return this.generation;
    }

    /**
     * Starts a new submission.
     *
     * @return the generation the submitted roll carries
     */
    long nextGeneration() {
        return ++this.generation;
    }

    /**
     * Forgets everything up to the current generation.
     *
     * <p>Called when the region unpacks the container itself: any roll still being computed describes
     * a container that no longer exists, and the completion of that roll counts itself as a stale
     * drop instead of publishing.
     */
    void invalidate() {
        this.generation++;
        this.pending = null;
    }

    /**
     * Takes the finished roll, if there is one.
     *
     * @return the roll, or {@code null} when nothing finished since the last access
     */
    @Nullable LootRoll take() {
        final @Nullable LootRoll roll = this.pending;
        this.pending = null;
        return roll;
    }

    /**
     * Records that a roll was submitted.
     */
    void expect() {
        this.inFlight.incrementAndGet();
    }

    /**
     * Keeps the future of the accepted submission, so a test can wait for it.
     *
     * @param submitted future of the submission
     */
    void track(final CompletableFuture<LootRoll> submitted) {
        this.future = submitted;
    }

    /**
     * Records that the submission never reached the pool.
     */
    void abandon() {
        this.inFlight.decrementAndGet();
    }

    /**
     * Reports whether a worker already failed on this container.
     *
     * @return {@code true} when the region should stop trying
     */
    boolean failed() {
        return this.failed;
    }

    /**
     * Publishes a finished roll for the next access, or counts why it is not published.
     *
     * @param roll    computed roll, {@code null} when the body threw
     * @param failure failure of the body, {@code null} on success
     */
    void publish(final @Nullable LootRoll roll, final @Nullable Throwable failure) {
        try {
            if (failure != null || roll == null) {
                this.failed = true;
                LootUnpack.metrics().failed();
                return;
            }
            LootUnpack.metrics().rolled(roll.workerNanos());
            if (roll.generation() != this.generation) {
                // the container was unpacked or resubmitted while this roll was running
                LootUnpack.metrics().staleDrop();
                return;
            }
            this.pending = roll;
        } finally {
            this.inFlight.decrementAndGet();
        }
    }

    /**
     * Waits for the roll that is currently in flight.
     *
     * <p>Only the tests call this, to measure what waiting for a roll would cost the region; the
     * production path never blocks.
     *
     * @param timeout how long to wait
     * @return {@code true} when nothing is in flight anymore
     * @throws InterruptedException if the wait was interrupted
     */
    public boolean awaitIdle(final Duration timeout) throws InterruptedException {
        final @Nullable CompletableFuture<LootRoll> running = this.future;
        if (running == null) {
            return true;
        }
        try {
            running.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException _) {
            return false;
        } catch (ExecutionException _) {
            // the counter has it and the region falls back on the next access
            return true;
        }
    }
}
