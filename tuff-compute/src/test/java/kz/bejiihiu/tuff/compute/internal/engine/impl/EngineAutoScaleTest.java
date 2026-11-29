package kz.bejiihiu.tuff.compute.internal.engine.impl;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.internal.adaptive.AdaptiveConcurrencyController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.assertEventually;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.engine;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.millis;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.millisNanos;
import static kz.bejiihiu.tuff.compute.internal.engine.impl.EngineTestSupport.settings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Autoscaling with {@code workers.threads == -1}: the adaptive controller is the only writer of the
 * pool size, so growth and shrink are decisions it takes and never a side effect of a submission.
 */
@Timeout(90)
class EngineAutoScaleTest {

    /** Permits of the default lane the pool arithmetic below has to account for. */
    private static final int LANE_PERMITS = 64;

    @Test
    void theAdaptiveControllerOwnsPoolGrowthAndIdleShrink() throws Exception {
        final EngineTestSupport.FakeClock clock = new EngineTestSupport.FakeClock();
        final ComputeSettings configuration = settings()
            .autoWorkers(1, 12, millis(50L))
            .metrics(new ComputeSettings.Metrics(true, false, Duration.ofSeconds(10), false, millis(20L)))
            .adaptive(new ComputeSettings.Adaptive(true, 1, 12, millis(100L), 5, 0.5d, 0.5d, 0.9d))
            .grace(Duration.ofSeconds(1))
            .defaultLane()
            .build();
        final ComputeEngineImpl engine = engine(configuration, clock, 8);
        final AsyncComputeScheduler compute = new AsyncComputeSchedulerImpl(engine);
        final CountDownLatch release = new CountDownLatch(1);
        compute.start();
        try {
            final AdaptiveConcurrencyController controller = engine.adaptiveController();
            assertTrue(controller != null, "the controller is always created");
            final int initial = engine.desiredWorkers();
            assertEquals(7, initial, "an eight processor budget starts seven workers");

            final List<CompletableFuture<Integer>> futures = new ArrayList<>();
            for (int index = 0; index < 10; index++) {
                futures.add(compute.submit(() -> {
                    release.await();
                    return 1;
                }));
            }
            assertEventually("the blocked backlog is queued", Duration.ofSeconds(5), () ->
                compute.metrics().queuedTasks() > 0);

            // a submission never resizes the pool: ten waiting tasks leave the size where it was
            assertEquals(initial, engine.desiredWorkers(),
                "only the adaptive controller may move the pool size");

            // latency pressure is a decision the controller takes, and the engine applies it in one
            // step to the pool, its concurrency gate and the quota
            for (int sample = 0; sample < 10; sample++) {
                controller.recordSample(millisNanos(100L), millisNanos(1L), false);
            }
            clock.advance(Duration.ofSeconds(2));
            engine.evaluateAdaptiveNow();

            final int shrunk = Math.max(1, initial - (int) Math.ceil(initial * 0.5d));
            assertEventually("the decision reaches the pool", Duration.ofSeconds(5), () ->
                engine.desiredWorkers() == shrunk
                    && compute.metrics().concurrencyLimit() == shrunk
                    && engine.totalLimit() == shrunk + LANE_PERMITS);

            release.countDown();
            for (final CompletableFuture<Integer> future : futures) {
                assertEquals(1, future.get(10L, TimeUnit.SECONDS));
            }
            assertEventually("every queued task ran", Duration.ofSeconds(10), () ->
                compute.metrics().queuedTasks() == 0);
        } finally {
            release.countDown();
            compute.shutdown();
            assertTrue(compute.awaitTermination(Duration.ofSeconds(10)));
        }
    }
}
