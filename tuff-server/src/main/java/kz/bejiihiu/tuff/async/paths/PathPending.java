package kz.bejiihiu.tuff.async.paths;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import kz.bejiihiu.tuff.compute.ComputeTaskHandle;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;

/**
 * One search that a navigation is waiting for.
 *
 * <p>Owned by the navigation, so a mob that is removed takes its request with it and there is no map
 * to keep in step with the world. One writer - the worker - publishes the result; one reader - the
 * region, at the start of the mob's next AI step - takes it. Everything else about the request is
 * fixed at the moment the search was submitted, which is what makes the validation at apply time a
 * handful of comparisons.
 */
public final class PathPending {

    private final Mob mob;
    private final Level level;
    private final Set<BlockPos> targets;
    private final int reachRange;
    private final int radius;
    private final int submittedTick;
    private final PathSearchTask task;
    private volatile @Nullable PathSearchResult result;
    private volatile @Nullable Throwable failure;
    private @Nullable ComputeTaskHandle<?> handle;
    private @Nullable CompletableFuture<?> tracked;

    /**
     * Creates a request.
     *
     * @param mob           mob the search is for
     * @param level         level the search was captured from
     * @param targets       positions the search is trying to reach
     * @param reachRange    distance at which a target counts as reached
     * @param radius        radius of the captured cube
     * @param submittedTick tick the search was submitted in
     * @param task          the search itself
     */
    PathPending(
        final Mob mob,
        final Level level,
        final Set<BlockPos> targets,
        final int reachRange,
        final int radius,
        final int submittedTick,
        final PathSearchTask task
    ) {
        this.mob = mob;
        this.level = level;
        this.targets = Set.copyOf(targets);
        this.reachRange = reachRange;
        this.radius = radius;
        this.submittedTick = submittedTick;
        this.task = task;
    }

    /**
     * Returns whether this request is the one a caller asked for again.
     *
     * <p>A goal that asks for the same target twice in a tick, or every tick while it walks, must not
     * queue a second search: the first answer is still the answer.
     *
     * @param wanted  positions the caller wants
     * @param reach   distance the caller accepts
     * @return {@code true} when this request already answers the call
     */
    boolean answers(final Set<BlockPos> wanted, final int reach) {
        return this.reachRange == reach && this.targets.equals(wanted);
    }

    /**
     * Returns how many ticks ago the search was submitted.
     *
     * @param tick current tick of the navigation
     * @return the age in ticks
     */
    int age(final int tick) {
        return tick - this.submittedTick;
    }

    Mob mob() {
        return this.mob;
    }

    Level level() {
        return this.level;
    }

    Set<BlockPos> targets() {
        return this.targets;
    }

    int reachRange() {
        return this.reachRange;
    }

    int radius() {
        return this.radius;
    }

    PathSearchTask task() {
        return this.task;
    }

    @Nullable PathSearchResult result() {
        return this.result;
    }

    @Nullable Throwable failure() {
        return this.failure;
    }

    /**
     * Publishes the result of the search, which is the only write the worker makes.
     *
     * @param searchResult what the search produced
     */
    void publish(final PathSearchResult searchResult) {
        this.result = searchResult;
    }

    /**
     * Publishes a failed search.
     *
     * @param thrown what the search threw
     */
    void fail(final Throwable thrown) {
        this.failure = thrown;
    }

    /**
     * Remembers the handle of the queued task, so it can be cancelled.
     *
     * @param queued handle of the submission
     */
    void handle(final ComputeTaskHandle<?> queued) {
        this.handle = queued;
    }

    /**
     * Remembers the future that completes after the result is published.
     *
     * <p>The future of the submission itself can complete before the callback that stores the result
     * has run, so waiting on it is not enough for a caller that wants to read the result.
     *
     * @param completion future that completes after the publication
     */
    void track(final CompletableFuture<?> completion) {
        this.tracked = completion;
    }

    /**
     * Asks the search to stop and releases the queue slot when it has not started.
     *
     * <p>Cancellation is cooperative: a search that already runs stops at its next check, and its
     * result is discarded either way.
     */
    void cancel() {
        this.task.cancel();
        final @Nullable ComputeTaskHandle<?> queued = this.handle;
        if (queued != null) {
            // a task that has not started yet is dropped from the queue instead of holding the slot
            queued.cancel();
        }
    }

    /**
     * Waits for the search to finish.
     *
     * <p>Only tests use this: the region never waits for a worker, it takes the result on the next
     * AI step if it is there. It exists so a gate can step the pipeline without sleeping.
     *
     * @param timeout how long to wait
     * @return {@code true} when the search finished, with or without a result
     * @throws InterruptedException if the wait was interrupted
     */
    public boolean awaitDone(final Duration timeout) throws InterruptedException {
        final @Nullable CompletableFuture<?> completion = this.tracked;
        if (completion == null) {
            return true;
        }
        try {
            completion.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException _) {
            return false;
        } catch (ExecutionException _) {
            // the failure is published on the request and counted by the apply step
            return true;
        }
    }
}
