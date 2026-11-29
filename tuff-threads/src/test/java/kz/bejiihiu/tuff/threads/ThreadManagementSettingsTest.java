package kz.bejiihiu.tuff.threads;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Locks the always-on contract of the settings tree: the defaults are the shipped numbers, and a value
 * outside its range is still rejected before anything is built.
 */
class ThreadManagementSettingsTest {

    @Test
    void theDefaultsCarryOnlyTheNumericLimits() {
        final ThreadManagementSettings settings = ThreadManagementSettings.defaults();

        assertEquals(new ThreadManagementSettings.Resources(1, -1), settings.resources(),
            "one reserved core and no global task cap");
        assertEquals(new ThreadManagementSettings.Lifecycle(), settings.lifecycle(),
            "the lifecycle record is a marker: the factory and the monitoring are unconditional");
        assertEquals(ThreadManagementSettings.RegionScheduler.EDF, settings.regionExecution().scheduler());
        assertEquals(-1, settings.regionExecution().threads(), "the region scheduler decides the tick count");
        assertEquals(
            new ThreadManagementSettings.RegionExecution.Kairos(-1, 30, 10),
            settings.regionExecution().kairos(),
            "the fund ceiling comes from the core count, thirty second keep alive, ten spawns per second"
        );
        assertFalse(settings.regionExecution().metricsJfr(), "per tick recording is diagnostics, off by default");
        assertEquals(
            new ThreadManagementSettings.AsyncCompute.TickPressure(0.25d, 19.0d, 19.5d, 3, 5, 2, 1),
            settings.tickPressure(),
            "a quarter of the regions lagging or one below 19 TPS starts the reserve ramp"
        );
        assertEquals(new ThreadManagementSettings.PoolSettings(), settings.executionPools().network());
        assertEquals(new ThreadManagementSettings.PoolSettings(), settings.executionPools().compute());
        assertEquals(new ThreadManagementSettings.Metrics(true, true), settings.metrics());
    }

    @Test
    void kairosNeedsNoOptInToBeRead() {
        final ThreadManagementSettings.RegionExecution region = new ThreadManagementSettings.RegionExecution(
            ThreadManagementSettings.RegionScheduler.KAIROS, -1, ThreadManagementSettings.RegionExecution.Kairos.defaults(), false
        );

        assertEquals(ThreadManagementSettings.RegionScheduler.KAIROS, region.scheduler());
    }

    @Test
    void threadCountsStillRejectNonsense() {
        assertThrows(
            IllegalArgumentException.class,
            () -> new ThreadManagementSettings.RegionExecution(
                ThreadManagementSettings.RegionScheduler.EDF, 0,
                ThreadManagementSettings.RegionExecution.Kairos.defaults(), false
            )
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> new ThreadManagementSettings.RegionExecution.Kairos(0, 30, 10)
        );
    }

    @Test
    void resourceLimitsStillRejectNonsense() {
        assertThrows(IllegalArgumentException.class, () -> new ThreadManagementSettings.Resources(-1, -1));
        assertThrows(IllegalArgumentException.class, () -> new ThreadManagementSettings.Resources(1, 0));
    }

    @Test
    void pressurePolicyStillRejectsAnInvertedBand() {
        assertThrows(
            IllegalArgumentException.class,
            () -> new ThreadManagementSettings.AsyncCompute.TickPressure(0.25d, 19.0d, 18.5d, 3, 5, 2, 1)
        );
    }

    @Test
    void managedPoolNeedsAThreadFloor() {
        final PoolSpec spec = PoolSpec.observeOnly(
            PoolId.CHUNK_WORKER, PoolKind.CHUNK, "Moonrise", "chunk generation"
        );

        assertEquals(CoverageLevel.L1, spec.coverage());
        assertThrows(IllegalArgumentException.class, () -> spec.withCoverage(CoverageLevel.L2));
    }

    @Test
    void elasticBudgetResolvesAgainstUsableCores() {
        assertEquals(2, ResourceBudget.elastic(0.5d, 0).resolveCores(4));
        assertEquals(1, ResourceBudget.elastic(0.1d, 0).resolveCores(4));
        assertEquals(3, ResourceBudget.fixed(3, 1).resolveCores(8));
        assertEquals(2, ResourceBudget.fixed(3, 1).resolveCores(2));
    }
}
