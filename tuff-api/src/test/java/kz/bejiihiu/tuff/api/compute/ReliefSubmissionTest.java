package kz.bejiihiu.tuff.api.compute;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.logging.Logger;
import kz.bejiihiu.tuff.compute.RegionRelief;
import kz.bejiihiu.tuff.compute.RegionReliefMetrics;
import kz.bejiihiu.tuff.compute.RegionReliefOwner;
import kz.bejiihiu.tuff.compute.RegionReliefWork;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract of {@link ReliefSubmission} against a faithful stand-in for the relief service.
 *
 * <p>The stand-in does what {@code RegionRelief} promises and nothing else: it computes on a worker
 * thread and dispatches the terminal call through the owner port, or it runs the work inline, or it
 * discards it. The real engine is exercised in the server module; this class pins the behaviour the
 * javadoc of the API describes - exactly one outcome, never off the region thread, cooperative
 * cancellation, the wait budget, the snapshot version and the inline fallback.
 *
 * <p>The region is a real single threaded executor: {@code thread()} is its thread, and
 * {@code runOnOwner} hands the task to it. Waits are latches and convergence polls, never fixed
 * sleeps.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ReliefSubmissionTest {

    private final AtomicBoolean pluginEnabled = new AtomicBoolean(true);
    private final Plugin plugin = plugin(this.pluginEnabled);
    private final World world = HandoffSubjects.world();
    private final List<ReliefOutcome<String>> outcomes = new CopyOnWriteArrayList<>();
    private final AtomicInteger snapshots = new AtomicInteger();
    private final AtomicInteger computes = new AtomicInteger();
    private final AtomicReference<Thread> computeThread = new AtomicReference<>();
    private final AtomicReference<Thread> callbackThread = new AtomicReference<>();

    private ExecutorService region;
    private ExecutorService workers;
    private TestRegion owner;

    @BeforeEach
    void startRegion() throws Exception {
        this.region = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "relief-test-region"));
        this.workers = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "relief-test-worker"));
        this.owner = new TestRegion(this.region);
    }

    @AfterEach
    void stopEverything() throws InterruptedException {
        this.region.shutdownNow();
        this.workers.shutdownNow();
        this.region.awaitTermination(5L, TimeUnit.SECONDS);
        this.workers.awaitTermination(5L, TimeUnit.SECONDS);
    }

    @Test
    void anAcceptedRequestComputesOffRegionAndDeliversOnTheRegionThread() throws Exception {
        final FakeRelief relief = new FakeRelief(this.workers, Mode.ASYNC, null);

        final ReliefHandle handle = this.submit(relief, this.request(null, null, this.upperCase()));

        assertEquals(ReliefExecution.ASYNC, handle.execution());
        this.awaitOutcomes(1);
        final ReliefOutcome.Applied<String> applied = asApplied(this.outcomes.get(0));
        assertEquals(ReliefExecution.ASYNC, applied.execution());
        assertEquals("SNAPSHOT", applied.value());
        assertSame(this.owner.thread(), this.callbackThread.get(), "the callback runs on the region thread");
        assertNotRegion(this.computeThread.get());
        assertEquals(1, this.computes.get());
        assertEquals(1, this.snapshots.get(), "the snapshot is taken once, on the region thread");
        assertTrue(handle.isDone());
    }

    @Test
    void anInlineRunReportsInlineAndAppliesOnTheCallingThread() throws Exception {
        final FakeRelief relief = new FakeRelief(this.workers, Mode.INLINE, null);

        final ReliefHandle handle = this.submit(relief, this.request(null, null, this.upperCase()));

        assertEquals(ReliefExecution.INLINE, handle.execution(), "the body already ran when submit returned");
        assertEquals(1, this.outcomes.size(), "the callback already ran as well");
        final ReliefOutcome.Applied<String> applied = asApplied(this.outcomes.get(0));
        assertEquals(ReliefExecution.INLINE, applied.execution());
        assertSame(this.owner.thread(), this.computeThread.get(), "an inline body runs on the region thread");
        assertEquals(1, this.snapshots.get(), "the fallback reuses the snapshot instead of taking a new one");
        assertTrue(handle.isDone());
    }

    @Test
    void aBudgetOfZeroIsRefusedWithoutTouchingTheReliefService() throws Exception {
        final FakeRelief relief = new FakeRelief(this.workers, Mode.ASYNC, null);

        final ReliefHandle handle = this.submit(relief, this.request(Duration.ZERO, null, this.upperCase()));

        assertEquals(ReliefExecution.REFUSED, handle.execution());
        assertTrue(handle.isDone(), "a refusal is terminal from the moment submit returns");
        assertEquals(0, relief.submissions.get(), "nothing may be queued for a caller that needs it now");
        assertEquals(0, this.outcomes.size(), "a refusal has no callback: nothing ran");
        assertEquals(0, this.snapshots.get(), "even the snapshot is not worth taking for a refusal");
    }

    @Test
    void aResultThatArrivesAfterTheBudgetIsDiscarded() throws Exception {
        final long startedBefore = System.nanoTime();
        final CountDownLatch release = new CountDownLatch(1);
        final FakeRelief relief = new FakeRelief(this.workers, Mode.ASYNC, release);

        final ReliefHandle handle = this.submit(relief, this.request(Duration.ofMillis(2L), null, this.upperCase()));

        // the budget runs from the submission, which started after this reading, so waiting past it
        // here guarantees the result is late by the time the gate opens
        this.awaitUntil("the budget is spent", Duration.ofSeconds(10L),
            () -> System.nanoTime() - startedBefore > TimeUnit.MILLISECONDS.toNanos(50L));
        release.countDown();

        this.awaitOutcomes(1);
        final ReliefOutcome.Rejected<String> rejected = asRejected(this.outcomes.get(0));
        assertEquals(ReliefOutcome.Reason.EXPIRED, rejected.reason());
        assertEquals(ReliefExecution.ASYNC, rejected.execution(), "the body did run, the value was just too late");
        assertTrue(handle.isDone());
    }

    @Test
    void anInlineResultIsNeverExpired() throws Exception {
        final FakeRelief relief = new FakeRelief(this.workers, Mode.INLINE, null);
        final long spinNanos = TimeUnit.MILLISECONDS.toNanos(2L);

        this.submit(relief, this.request(Duration.ofNanos(1L), null, value -> {
            // the body alone outlives the budget; work the region already paid for is still applied
            final long started = System.nanoTime();
            while (System.nanoTime() - started < spinNanos) {
                Thread.onSpinWait();
            }
            return value.toUpperCase(Locale.ROOT);
        }));

        final ReliefOutcome.Applied<String> applied = asApplied(this.outcomes.get(0));
        assertEquals(ReliefExecution.INLINE, applied.execution());
    }

    @Test
    void cancellingOnTheRegionThreadReportsExactlyOneCancellation() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final FakeRelief relief = new FakeRelief(this.workers, Mode.ASYNC, release);

        final ReliefHandle handle = this.submit(relief, this.request(null, null, this.upperCase()));
        assertTrue(this.onRegion(handle::cancel), "the first cancel moves the request");

        final ReliefOutcome.Rejected<String> rejected = asRejected(this.outcomes.get(0));
        assertEquals(ReliefOutcome.Reason.CANCELLED, rejected.reason());
        assertTrue(handle.isCancelled());
        assertTrue(handle.isDone());
        assertFalse(this.onRegion(handle::cancel), "cancellation is idempotent");

        release.countDown();
        this.awaitUntil("the worker finished", Duration.ofSeconds(10L), () -> this.computes.get() == 1);
        this.awaitUntil("the dropped result was handled", Duration.ofSeconds(10L), handle::isDone);
        assertEquals(1, this.outcomes.size(), "the cancelled request must not report a second outcome");
    }

    @Test
    void cancellingFromAnotherThreadLeavesTheCallbackOnTheRegionThread() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final FakeRelief relief = new FakeRelief(this.workers, Mode.ASYNC, release);

        final ReliefHandle handle = this.submit(relief, this.request(null, null, this.upperCase()));
        assertTrue(handle.cancel(), "a foreign thread may request cancellation");

        release.countDown();
        this.awaitOutcomes(1);
        final ReliefOutcome.Rejected<String> rejected = asRejected(this.outcomes.get(0));
        assertEquals(ReliefOutcome.Reason.CANCELLED, rejected.reason());
        assertSame(this.owner.thread(), this.callbackThread.get());
    }

    @Test
    void aSnapshotWhoseVersionMovedOnIsDiscardedAsStale() throws Exception {
        final AtomicLong version = new AtomicLong(7L);
        final CountDownLatch release = new CountDownLatch(1);
        final FakeRelief relief = new FakeRelief(this.workers, Mode.ASYNC, release);

        final ReliefHandle handle = this.submit(relief, this.request(null, version::get, this.upperCase()));
        version.incrementAndGet();
        release.countDown();

        this.awaitOutcomes(1);
        final ReliefOutcome.Rejected<String> rejected = asRejected(this.outcomes.get(0));
        assertEquals(ReliefOutcome.Reason.STALE, rejected.reason());
        assertTrue(handle.isDone());
    }

    @Test
    void aSnapshotWithAStableVersionIsApplied() throws Exception {
        final AtomicLong version = new AtomicLong(7L);
        final FakeRelief relief = new FakeRelief(this.workers, Mode.ASYNC, null);

        this.submit(relief, this.request(null, version::get, this.upperCase()));

        this.awaitOutcomes(1);
        assertInstanceOf(ReliefOutcome.Applied.class, this.outcomes.get(0));
    }

    @Test
    void aFailingBodyIsReportedOnceAndNeverRerun() throws Exception {
        final IllegalStateException boom = new IllegalStateException("boom");
        final FakeRelief relief = new FakeRelief(this.workers, Mode.ASYNC, null);

        final ReliefHandle handle = this.submit(relief, this.request(null, null, value -> {
            this.computes.incrementAndGet();
            throw boom;
        }));

        this.awaitOutcomes(1);
        final ReliefOutcome.Failed<String> failed = asFailed(this.outcomes.get(0));
        assertSame(boom, failed.failure(), "the original throwable is delivered as it was thrown");
        assertEquals(ReliefExecution.ASYNC, failed.execution());
        assertEquals(1, this.computes.get(), "a failed body is never rerun");
        assertTrue(handle.isDone());
    }

    @Test
    void aDiscardDeliveredOffTheRegionThreadNeverReachesTheCallback() throws Exception {
        final FakeRelief relief = new FakeRelief(this.workers, Mode.OFF_REGION_DISCARD, null);

        final ReliefHandle handle = this.submit(relief, this.request(null, null, this.upperCase()));

        this.awaitUntil("the off-region discard was handled", Duration.ofSeconds(10L), handle::isDone);
        assertEquals(0, this.outcomes.size(), "a foreign thread is never allowed to run the callback");
        assertTrue(this.owner.escaped.isEmpty(), "and the drop itself must not throw into the worker");
    }

    @Test
    void aDisabledPluginEndsTheRequestWithoutACallback() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final FakeRelief relief = new FakeRelief(this.workers, Mode.ASYNC, release);

        final ReliefHandle handle = this.submit(relief, this.request(null, null, this.upperCase()));
        this.pluginEnabled.set(false);
        release.countDown();

        this.awaitUntil("the request ended", Duration.ofSeconds(10L), handle::isDone);
        this.awaitUntil("the worker finished", Duration.ofSeconds(10L), () -> this.computes.get() == 1);
        assertEquals(0, this.outcomes.size(), "a disabled plugin has no state a callback could touch");
    }

    @Test
    void aCallbackThatThrowsDoesNotEscape() throws Exception {
        final FakeRelief relief = new FakeRelief(this.workers, Mode.ASYNC, null);
        final ReliefRequest<String, String> request = ReliefRequest.<String, String>builder(this.plugin, this.world, 0, 0)
            .snapshot(this::snapshot)
            .compute(this.upperCase())
            .complete(outcome -> {
                this.outcomes.add(outcome);
                throw new IllegalStateException("handler bug");
            })
            .build();

        final ReliefHandle handle = this.submit(relief, request);

        this.awaitUntil("the handler ran", Duration.ofSeconds(10L), () -> this.outcomes.size() == 1);
        this.awaitUntil("the request ended", Duration.ofSeconds(10L), handle::isDone);
        assertTrue(this.owner.escaped.isEmpty(), "the handler's own failure is logged, not rethrown into the region");
    }

    @Test
    void submittingFromTheWrongThreadIsRejectedBeforeAnythingRuns() {
        final FakeRelief relief = new FakeRelief(this.workers, Mode.ASYNC, null);
        final ReliefRequest<String, String> request = this.request(null, null, this.upperCase());

        assertThrows(IllegalStateException.class, () -> ReliefSubmission.start(relief, this.owner, request));
        assertEquals(0, relief.submissions.get(), "a wrong-thread submission reaches nothing");
        assertEquals(0, this.outcomes.size(), "and nothing is reported");
        assertEquals(0, this.snapshots.get(), "and takes no snapshot");
    }

    @Test
    void aQueuedRequestThatExpiresReportsWhereTheBodyReallyRan() throws Exception {
        // the gate keeps the worker from rerunning the body before submit has returned: without it
        // a fast machine turns the handle's execution into INLINE before this thread reads it
        final CountDownLatch gate = new CountDownLatch(1);
        final FakeRelief relief = new FakeRelief(this.workers, Mode.EXPIRED_RERUN, gate);

        final ReliefHandle handle = this.submit(relief, this.request(null, null, this.upperCase()));

        assertEquals(ReliefExecution.ASYNC, handle.execution(), "the submission was handed to the pool");
        gate.countDown();
        this.awaitOutcomes(1);
        final ReliefOutcome.Applied<String> applied = asApplied(this.outcomes.get(0));
        assertEquals(ReliefExecution.INLINE, applied.execution(), "the expired request reran on the region thread");
        assertSame(this.owner.thread(), this.computeThread.get());
    }

    @Test
    void anAcceptedRequestEndsInExactlyOneOutcome() throws Exception {
        final FakeRelief relief = new FakeRelief(this.workers, Mode.ASYNC, null);

        final ReliefHandle handle = this.submit(relief, this.request(null, null, this.upperCase()));
        this.awaitOutcomes(1);
        handle.cancel();
        this.awaitUntil("the region is idle again", Duration.ofSeconds(10L), () -> !this.owner.busy());
        assertEquals(1, this.outcomes.size());
    }

    private ReliefHandle submit(final RegionRelief relief, final ReliefRequest<String, String> request) throws Exception {
        return this.onRegion(() -> ReliefSubmission.start(relief, this.owner, request));
    }

    private ReliefRequest<String, String> request(
        final @Nullable Duration budget,
        final @Nullable LongSupplier version,
        final ReliefRequest.Computation<String, String> compute
    ) {
        final ReliefRequest.Builder<String, String> builder = ReliefRequest.<String, String>builder(this.plugin, this.world, 3, 4)
            .label("unit")
            .snapshot(this::snapshot)
            .compute(compute)
            .complete(outcome -> {
                this.callbackThread.set(Thread.currentThread());
                this.outcomes.add(outcome);
            });
        if (budget != null) {
            builder.waitBudget(budget);
        }
        if (version != null) {
            builder.snapshotVersion(version);
        }
        return builder.build();
    }

    private ReliefRequest.Computation<String, String> upperCase() {
        return value -> {
            this.computes.incrementAndGet();
            this.computeThread.set(Thread.currentThread());
            return value.toUpperCase(Locale.ROOT);
        };
    }

    private String snapshot() {
        this.snapshots.incrementAndGet();
        assertSame(this.owner.thread(), Thread.currentThread(), "a snapshot is always taken on the region thread");
        return "snapshot";
    }

    private <T> T onRegion(final Callable<T> action) throws Exception {
        return this.region.submit(action).get(10L, TimeUnit.SECONDS);
    }

    private void awaitOutcomes(final int expected) {
        this.awaitUntil("the request reported " + expected + " outcome(s)", Duration.ofSeconds(10L),
            () -> this.outcomes.size() >= expected);
    }

    private void awaitUntil(final String what, final Duration timeout, final BooleanSupplier condition) {
        final long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    private static void assertNotRegion(final @Nullable Thread thread) {
        assertTrue(thread != null, "the body must run");
        assertFalse(thread.getName().endsWith("-region"), "the body must not run on the region thread");
    }

    @SuppressWarnings("unchecked")
    private static ReliefOutcome.Applied<String> asApplied(final ReliefOutcome<String> outcome) {
        assertInstanceOf(ReliefOutcome.Applied.class, outcome);
        return (ReliefOutcome.Applied<String>) outcome;
    }

    @SuppressWarnings("unchecked")
    private static ReliefOutcome.Rejected<String> asRejected(final ReliefOutcome<String> outcome) {
        assertInstanceOf(ReliefOutcome.Rejected.class, outcome);
        return (ReliefOutcome.Rejected<String>) outcome;
    }

    @SuppressWarnings("unchecked")
    private static ReliefOutcome.Failed<String> asFailed(final ReliefOutcome<String> outcome) {
        assertInstanceOf(ReliefOutcome.Failed.class, outcome);
        return (ReliefOutcome.Failed<String>) outcome;
    }

    private static Plugin plugin(final AtomicBoolean enabled) {
        final Logger logger = HandoffSubjects.capturingLogger(new CopyOnWriteArrayList<>());
        return (Plugin) Proxy.newProxyInstance(
            Plugin.class.getClassLoader(),
            new Class<?>[] {Plugin.class},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "getName" -> "relief-test";
                case "getLogger" -> logger;
                case "isEnabled" -> enabled.get();
                case "toString" -> "ReliefTestPlugin";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == arguments[0];
                default -> throw new UnsupportedOperationException(method.getName());
            }
        );
    }

    /**
     * How the stand-in relief service should behave for one submission.
     */
    private enum Mode {

        /**
         * Compute on a worker thread, then dispatch the terminal call to the owner.
         */
        ASYNC,

        /**
         * Run the body and the applicator on the calling thread, like a refused submission does.
         */
        INLINE,

        /**
         * Compute on a worker thread, then report the discard from that worker, which is the one
         * documented case where the relief service cannot reach the owner thread.
         */
        OFF_REGION_DISCARD,

        /**
         * Answer "handed to the pool", then behave like a queued request that expired: the body runs
         * on the owner thread and the result is applied from there.
         */
        EXPIRED_RERUN
    }

    /**
     * The relief service, faithful to the {@link RegionRelief} contract for the paths the API uses.
     */
    private static final class FakeRelief implements RegionRelief {

        private final ExecutorService workers;
        private final Mode mode;
        private final @Nullable CountDownLatch computeGate;
        private final AtomicInteger submissions = new AtomicInteger();

        private FakeRelief(
            final ExecutorService workers,
            final Mode mode,
            final @Nullable CountDownLatch computeGate
        ) {
            this.workers = workers;
            this.mode = mode;
            this.computeGate = computeGate;
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public <S, R> boolean submit(final RegionReliefOwner owner, final RegionReliefWork<S, R> work) {
            this.submissions.incrementAndGet();
            return switch (this.mode) {
                case ASYNC -> {
                    final S snapshot = work.snapshot();
                    this.workers.execute(() -> {
                        final R value;
                        try {
                            value = this.compute(work, snapshot);
                        } catch (final Exception failure) {
                            owner.runOnOwner(() -> work.onFailure(failure));
                            return;
                        }
                        owner.runOnOwner(() -> work.apply(value));
                    });
                    yield true;
                }
                case INLINE -> {
                    final R value;
                    try {
                        value = this.compute(work, work.snapshot());
                    } catch (final Exception failure) {
                        work.onFailure(failure);
                        yield false;
                    }
                    work.apply(value);
                    yield false;
                }
                case OFF_REGION_DISCARD -> {
                    final S snapshot = work.snapshot();
                    this.workers.execute(() -> {
                        try {
                            this.compute(work, snapshot);
                        } catch (Exception _) {
                            // the discard is what this mode is about
                        }
                        work.onDiscard(RegionReliefWork.Reason.DROPPED);
                    });
                    yield true;
                }
                case EXPIRED_RERUN -> {
                    final S snapshot = work.snapshot();
                    this.workers.execute(() -> owner.runOnOwner(() -> {
                        final R value;
                        try {
                            value = this.compute(work, snapshot);
                        } catch (final Exception failure) {
                            work.onFailure(failure);
                            return;
                        }
                        work.apply(value);
                    }));
                    yield true;
                }
            };
        }

        private <S, R> R compute(final RegionReliefWork<S, R> work, final S snapshot) throws Exception {
            if (this.computeGate != null && !this.computeGate.await(10L, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the compute gate was never released");
            }
            return work.compute(snapshot);
        }

        @Override
        public int cancel(final RegionReliefOwner owner) {
            return 0;
        }

        @Override
        public RegionReliefMetrics metrics() {
            return RegionReliefMetrics.empty();
        }
    }

    /**
     * A single threaded executor standing in for a region thread.
     */
    private static final class TestRegion implements RegionReliefOwner {

        private final ExecutorService executor;
        private final Thread thread;
        private final AtomicInteger pending = new AtomicInteger();
        private final List<Throwable> escaped = new CopyOnWriteArrayList<>();
        private volatile boolean stopped;

        private TestRegion(final ExecutorService executor) throws Exception {
            this.executor = executor;
            this.thread = executor.submit(Thread::currentThread).get(10L, TimeUnit.SECONDS);
        }

        @Override
        public Thread thread() {
            return this.thread;
        }

        @Override
        public boolean isCurrent(final long epoch) {
            return !this.stopped;
        }

        @Override
        public boolean isStopped() {
            return this.stopped;
        }

        @Override
        public void runOnOwner(final Runnable task) {
            if (Thread.currentThread() == this.thread) {
                task.run();
                return;
            }
            this.pending.incrementAndGet();
            this.executor.execute(() -> {
                try {
                    task.run();
                } catch (final Throwable failure) {
                    this.escaped.add(failure);
                } finally {
                    this.pending.decrementAndGet();
                }
            });
        }

        private boolean busy() {
            return this.pending.get() > 0;
        }

        @Override
        public String toString() {
            return "TestRegion{" + this.thread.getName() + '}';
        }
    }
}
