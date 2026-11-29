package kz.bejiihiu.tuff.threads.scenario;

import java.time.Duration;
import java.util.List;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.bootstrap.ComputeUtmiAdapter;
import kz.bejiihiu.tuff.threads.DegradedReason;
import kz.bejiihiu.tuff.threads.Lease;
import kz.bejiihiu.tuff.threads.LeaseRequest;
import kz.bejiihiu.tuff.threads.LeaseTimeoutException;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.ResourceSnapshot;
import kz.bejiihiu.tuff.threads.SheddingReport;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.internal.impl.metrics.MetricsConfig;
import kz.bejiihiu.tuff.threads.internal.impl.metrics.ResourceSampler;
import kz.bejiihiu.tuff.threads.pressure.TickPressureMonitor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Scenario 5: the switches that used to turn a feature off cannot turn it off any more.
 *
 * <p>The three retired keys - tick pressure, load shedding and metrics - are still accepted by the
 * hand-written settings of these scenarios as {@code false}, because that is exactly how a reader
 * still passing the old value behaves. The invariant is the opposite of the old one: pressure decides,
 * shedding withholds and the sampler measures even when the removed argument says otherwise.
 */
@Timeout(120)
class AlwaysOnScenarioTest {

    @Test
    void theRemovedPressureSwitchStillYieldsCores() {
        final ThreadManagementSettings settings = ScenarioFixtures.settings(
            true, 1, true, ScenarioFixtures.pressure(false), true
        );
        final ScenarioFixtures.Harness harness = ScenarioFixtures.Harness.create(
            16, settings, ScenarioFixtures.network(1, 1)
        );
        final ComputeSettings compute = ComputeSettings.defaults();
        final TickPressureMonitor monitor = new TickPressureMonitor(
            ScenarioFixtures.pressure(false), harness.controller::usableCores
        );
        final ComputeUtmiAdapter adapter = ComputeUtmiAdapter.attach(
            harness.runtime, compute, monitor, ScenarioFixtures.noReserve()
        );
        harness.refresh();
        monitor.bind(adapter.pressureSink());
        final ScenarioFixtures.RecordingEngine engine = new ScenarioFixtures.RecordingEngine(compute);
        adapter.bind(engine);

        for (int second = 0; second <= 1; second++) {
            monitor.onSample(ScenarioFixtures.pass(ScenarioFixtures.lagging()), harness.clock.nanoTime());
            harness.clock.advanceSeconds(1);
        }

        assertNotNull(monitor.snapshot(), "the monitor always publishes its decision");
        assertEquals(1, monitor.reserve(), "a lagging region yields a core whatever the removed switch said");
        assertFalse(engine.budgets().isEmpty(), "the reserve must reach the engine");
        assertEquals(adapter.processors(), engine.budgets().getLast(),
            "the applied budget and the printed one are the same number");
    }

    @Test
    void theRemovedSheddingSwitchStillWithholdsACore() {
        final ThreadManagementSettings settings = ScenarioFixtures.settings(
            true, 1, false, ScenarioFixtures.pressure(false), true
        );
        final ScenarioFixtures.Harness harness = ScenarioFixtures.Harness.create(
            16, settings, ScenarioFixtures.compute(1, -1, 4), ScenarioFixtures.network(1, 1)
        );
        final List<Lease> compute = List.of(
            harness.controller.acquire(LeaseRequest.immediate(PoolId.COMPUTE, harness.deadline())),
            harness.controller.acquire(LeaseRequest.immediate(PoolId.COMPUTE, harness.deadline())),
            harness.controller.acquire(LeaseRequest.immediate(PoolId.COMPUTE, harness.deadline())),
            harness.controller.acquire(LeaseRequest.immediate(PoolId.COMPUTE, harness.deadline()))
        );
        final Lease network = harness.controller.acquire(LeaseRequest.immediate(PoolId.NETWORK, harness.deadline()));
        final Thread waiter = ScenarioFixtures.waiter(
            harness.controller, harness.clock, PoolId.NETWORK, Duration.ofMinutes(1)
        );
        waiter.start();
        ScenarioFixtures.awaitWaiting(harness.controller, PoolId.NETWORK, 1);

        for (int attempt = 0; attempt < 10; attempt++) {
            assertThrows(
                LeaseTimeoutException.class,
                () -> harness.controller.acquire(LeaseRequest.immediate(PoolId.COMPUTE, harness.deadline()))
            );
            harness.clock.advanceSeconds(1);
        }

        final SheddingReport report = harness.controller.sheddingReport();
        assertTrue(report.active(), "the policy withholds a core under a parked critical request");
        assertNotEquals(SheddingReport.State.DORMANT, report.state(), "the critical lane can lease here");
        assertEquals(4 - report.shedCores(), harness.controller.budget(PoolId.COMPUTE).orElseThrow().cores(),
            "the shed capacity is the declared cap minus what was withheld");
        assertEquals(List.of(PoolId.COMPUTE), report.pools());
        assertTrue(harness.controller.degradedReasons(PoolId.COMPUTE).contains(DegradedReason.LOAD_SHEDDING));
        assertTrue(harness.controller.degradedReasons(PoolId.NETWORK).contains(DegradedReason.CRITICAL_POOL_PRESSURE));
        assertFalse(report.summary().contains("off"), report.summary());

        harness.controller.close();
        ScenarioFixtures.awaitFinished(waiter);
        network.release();
        for (final Lease lease : compute) {
            lease.release();
        }
    }

    @Test
    void theRemovedMetricsSwitchCannotStopTheSamplerFromMeasuring() {
        final ThreadManagementSettings settings = ScenarioFixtures.settings(
            true, 1, false, ScenarioFixtures.pressure(false), false
        );
        final ScenarioFixtures.Harness harness = ScenarioFixtures.Harness.create(
            16, settings, ScenarioFixtures.compute(1, -1, 2), ScenarioFixtures.service()
        );
        final ScenarioFixtures.CountingProbe probe = new ScenarioFixtures.CountingProbe(
            PoolId.COMPUTE, () -> ScenarioFixtures.Reading.of(3L, 2L)
        );
        final ResourceSampler sampler = ScenarioFixtures.sampler(
            harness,
            new MetricsConfig(true, true, Duration.ofSeconds(1L), Duration.ofSeconds(30L)),
            List.of(probe),
            new ScenarioFixtures.FakeCounters()
        );

        final ResourceSnapshot snapshot = sampler.sampleNow();
        assertEquals(1, probe.calls(), "the sampler always runs its probes");
        assertEquals(3L, snapshot.pool(PoolId.COMPUTE).orElseThrow().queuedTasks(),
            "a measured value, not the structural -1 of a disabled collector");
        assertEquals(2L, snapshot.pool(PoolId.COMPUTE).orElseThrow().queueCapacity());
        assertFalse(snapshot.pools().stream().allMatch(pool -> pool.queuedTasks() == -1L),
            "-1 is only the answer where the layer genuinely has no source");
    }
}
