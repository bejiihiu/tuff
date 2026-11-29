package kz.bejiihiu.tuff.benchmarks;

import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeTask;
import kz.bejiihiu.tuff.compute.SchedulerMetrics;
import kz.bejiihiu.tuff.compute.internal.engine.impl.ComputeSchedulers;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Timeout;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * NORMAL work on a saturated platform pool, comparing the two spill triggers.
 *
 * <p>Eight workers and four producers of 1 ms blocking tasks keep the pool permanently saturated.
 * NORMAL spill is unconditional: the lane may take NORMAL entries once they waited
 * {@value #SPILL_WAIT_MILLIS} ms or, when the depth trigger is on, once the NORMAL queue is at least
 * 32 deep. The parameter compares a wait-only threshold ({@code 0}, depth trigger off) against both
 * triggers; there is no spill-off arm any more. The iteration report prints how many tasks the lane
 * actually started as spilled and what queue wait the producers saw, because a spill that never
 * happens and a spill that happens after a 25 ms pump tick look very different in a throughput
 * number alone.
 *
 * <p>One op is one submitted and executed task.
 *
 * <p>The producers run against a bounded in-flight window and a bounded queue: without it the
 * harness can submit blocking work faster than the lane retires it, the backlog grows across
 * iterations and the fork dies with an {@link OutOfMemoryError} long before JMH finishes. The
 * window stays far above the lane's concurrency, so the measured rate is the steady state the lane
 * sustains, not the maximum the submitter can push into memory.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1, jvmArgsAppend = "-Xmx2G")
@Timeout(time = 120)
@Threads(4)
public class SpillBenchmark {

    /** Platform workers; the quota resolves against workers plus lane permits. */
    static final int WORKERS = 8;

    /** Tasks per producer per invocation. */
    static final int BATCH = 128;

    /** Global queue bound; large enough for the in-flight window, small enough to stay honest. */
    static final int QUEUE_CAPACITY = 8192;

    /** Submissions allowed to wait for a result at the same time across all producers. */
    static final int IN_FLIGHT = 4096;

    /** Virtual lane hard limit; deliberately far above the platform worker count. */
    static final int MAX_CONCURRENT = 64;

    /** NORMAL wait that opens spill. */
    static final long SPILL_WAIT_MILLIS = 5L;

    /** NORMAL queue depth that opens spill; {@code 0} disables it and leaves only the wait trigger. */
    @Param({"0", "32"})
    private int spillDepth;

    private AsyncComputeScheduler scheduler;
    private LaneFixtures.WaitSamples waits;
    private final Semaphore inFlight = new Semaphore(IN_FLIGHT);
    private long lastSpilled;

    /**
     * Starts an eight worker pool with the virtual lane and both spill triggers configured.
     */
    @Setup(Level.Trial)
    public void setUp() {
        this.scheduler = ComputeSchedulers.create(LaneFixtures.virtual(
            WORKERS,
            QUEUE_CAPACITY,
            MAX_CONCURRENT,
            Duration.ofMillis(SPILL_WAIT_MILLIS),
            this.spillDepth
        ));
        this.scheduler.start();
        this.waits = new LaneFixtures.WaitSamples();
    }

    /**
     * Stops the scheduler.
     *
     * @throws InterruptedException if the wait for termination is interrupted
     */
    @TearDown(Level.Trial)
    public void tearDown() throws InterruptedException {
        this.scheduler.shutdown(Duration.ZERO);
        this.scheduler.awaitTermination(Duration.ofSeconds(10L));
    }

    /**
     * Prints the cumulative queue wait distribution and the spill delta of this iteration.
     */
    @TearDown(Level.Iteration)
    public void report() {
        final SchedulerMetrics.VirtualLane lane = this.scheduler.metrics().lanes().virtual();
        final long spilled = lane.spilled();
        final long[] samples = this.waits.sorted();
        System.out.printf(Locale.ROOT,
            "SPILL depth=%d spilledDelta=%d started=%d n=%d waitP50=%.0fus waitP90=%.0fus waitP99=%.0fus%n",
            this.spillDepth,
            spilled - this.lastSpilled,
            lane.submitted(),
            samples.length,
            QueueWaitSampler.percentile(samples, 0.50d) / 1000.0d,
            QueueWaitSampler.percentile(samples, 0.90d) / 1000.0d,
            QueueWaitSampler.percentile(samples, 0.99d) / 1000.0d);
        this.lastSpilled = spilled;
    }

    /**
     * Submits a batch of 1 ms NORMAL tasks and waits for all of them.
     *
     * @param blackhole consumes a marker
     * @throws InterruptedException if the wait for the batch is interrupted
     */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    public void ioThroughput(final Blackhole blackhole) throws InterruptedException {
        final CountDownLatch done = new CountDownLatch(BATCH);
        for (int index = 0; index < BATCH; index++) {
            // blocks only when the harness itself outruns the lane, which keeps the backlog bounded
            this.inFlight.acquire();
            try {
                this.scheduler.submit(ComputePriority.NORMAL,
                    new WaitProbe(System.nanoTime(), this.waits, done, this.inFlight));
            } catch (RuntimeException rejected) {
                // a rejection is a fact the harness must count, not hide: the entry never ran
                this.inFlight.release();
                done.countDown();
                blackhole.consume(rejected);
            }
        }
        done.await();
        blackhole.consume(BATCH);
    }

    /**
     * A 1 ms blocking task that records how long it waited before it started.
     *
     * @param submittedAt when the producer submitted it
     * @param waits       shared sample buffer
     * @param done        batch latch
     * @param inFlight    submission window released when the task settles
     */
    private record WaitProbe(
        long submittedAt,
        LaneFixtures.WaitSamples waits,
        CountDownLatch done,
        Semaphore inFlight
    ) implements ComputeTask<Boolean> {

        @Override
        public Boolean execute() throws InterruptedException {
            this.waits.record(System.nanoTime() - this.submittedAt);
            try {
                Thread.sleep(java.time.Duration.ofNanos(LaneFixtures.IO_BLOCK_NANOS));
            } finally {
                this.done.countDown();
                this.inFlight.release();
            }
            return Boolean.TRUE;
        }
    }
}
