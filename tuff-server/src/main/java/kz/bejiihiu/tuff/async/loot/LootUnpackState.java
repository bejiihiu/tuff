package kz.bejiihiu.tuff.async.loot;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.loot.LootTable;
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

    private final AtomicBoolean entered = new AtomicBoolean();

    private volatile @Nullable LootRoll pending;

    private volatile @Nullable CompletableFuture<LootRoll> future;

    private volatile long generation;

    private volatile @Nullable LootTable submitted;

    private volatile @Nullable Player opener;

    private volatile @Nullable LootTable failedTable;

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
        return this.entered.compareAndSet(false, true);
    }

    /**
     * Releases the ownership taken by {@link #enter}.
     */
    void exit() {
        this.entered.set(false);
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
        this.opener = null;
    }

    /**
     * Takes the finished roll, if there is one, together with the player who opened the container.
     *
     * @return the finished roll and its opener, or {@code null} when nothing finished since the last
     *     access
     */
    @Nullable Finished take() {
        final @Nullable LootRoll roll = this.pending;
        final @Nullable Player player = this.opener;
        this.pending = null;
        this.opener = null;
        return roll == null ? null : new Finished(roll, player);
    }

    /**
     * Records that a roll was submitted for the given table.
     *
     * @param table  table the submitted roll will read, remembered so a failure can be tied to it
     * @param opener player who opened the container, kept on the region so the apply can grant the loot
     *               criterion and hand the event the entity vanilla would hand it
     */
    void expect(final LootTable table, final @Nullable Player opener) {
        this.submitted = table;
        this.opener = opener;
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
     * Reports whether a worker already failed on this table.
     *
     * <p>A failure is tied to the table instance it happened on: a reload hands out a new instance, and
     * the container gets a fresh chance instead of staying inline for the rest of its life.
     *
     * @param table table the container would roll now
     * @return {@code true} when the region should not try again
     */
    boolean failedFor(final LootTable table) {
        final @Nullable LootTable failed = this.failedTable;
        if (failed == null) {
            return false;
        }
        if (failed != table) {
            this.failedTable = null;
            return false;
        }
        return true;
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
                this.failedTable = this.submitted;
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

    /**
     * A finished roll and the player who asked for it.
     *
     * <p>The player never reaches a worker: this value is built and read on the region thread only, so
     * the apply can grant the loot criterion and hand the event the entity vanilla hands it, even when
     * the access that applies the roll is a menu read without a player.
     *
     * @param roll   computed roll
     * @param opener player who opened the container, or {@code null} for a read that opened it
     */
    record Finished(LootRoll roll, @Nullable Player opener) {
    }
}
