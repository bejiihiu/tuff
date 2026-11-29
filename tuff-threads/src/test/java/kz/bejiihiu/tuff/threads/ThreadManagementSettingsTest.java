package kz.bejiihiu.tuff.threads;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Locks the always-on contract of the settings tree and the validation phase two builds on.
 *
 * <p>Every feature is on and no caller can construct a settings object that says otherwise: the old
 * switches still exist as deprecated accessors and constructors, and this test pins that they answer
 * the always-on value whatever was passed in. That is what keeps a leftover call site from silently
 * reintroducing an off mode.
 */
class ThreadManagementSettingsTest {

    @Test
    void defaultsAreAlwaysOn() {
        final ThreadManagementSettings settings = ThreadManagementSettings.defaults();

        assertTrue(settings.enabled());
        assertTrue(settings.anyManagementEnabled());
        assertTrue(settings.computeManaged());
        assertTrue(settings.regionExecution().managed());
        assertTrue(settings.regionExecution().preserveFoliaScheduling());
        assertTrue(settings.regionExecution().kairosUnstable());
        assertTrue(settings.regionExecution().kairos().elastic());
        assertTrue(settings.resources().loadShedding());
        assertTrue(settings.resources().cpuAware());
        assertTrue(settings.lifecycle().centralizedThreadFactory());
        assertTrue(settings.lifecycle().monitorThreads());
        assertTrue(settings.asyncCompute().managed());
        assertTrue(settings.tickPressure().enabled());
        assertTrue(settings.executionPools().network().managed());
        assertTrue(settings.executionPools().chunkSystem().preserveSpecialization());
        assertTrue(settings.executionPools().compute().managed());
        assertTrue(settings.metrics().enabled());
        assertEquals(1, settings.resources().reserveCores());
    }

    @Test
    void removedSwitchesCannotBringAModeBack() {
        final ThreadManagementSettings settings = new ThreadManagementSettings(
            false,
            new ThreadManagementSettings.Resources(false, 1, -1, false),
            new ThreadManagementSettings.Lifecycle(false, false),
            new ThreadManagementSettings.RegionExecution(
                false, false, ThreadManagementSettings.RegionScheduler.EDF, -1, 4, false,
                new ThreadManagementSettings.RegionExecution.Kairos(false, -1, 30, 10), false
            ),
            new ThreadManagementSettings.AsyncCompute(false, -1,
                new ThreadManagementSettings.AsyncCompute.TickPressure(false, 0.25d, 19.0d, 19.5d, 3, 5, 2, 1)),
            new ThreadManagementSettings.Pools(
                new ThreadManagementSettings.PoolSettings(false, false),
                new ThreadManagementSettings.PoolSettings(false, false),
                new ThreadManagementSettings.PoolSettings(false, false)
            ),
            new ThreadManagementSettings.Metrics(false, true, true)
        );

        assertTrue(settings.enabled());
        assertTrue(settings.anyManagementEnabled());
        assertTrue(settings.regionExecution().managed());
        assertTrue(settings.regionExecution().kairosUnstable());
        assertTrue(settings.regionExecution().kairos().elastic());
        assertTrue(settings.resources().loadShedding());
        assertTrue(settings.lifecycle().monitorThreads());
        assertTrue(settings.asyncCompute().managed());
        assertTrue(settings.tickPressure().enabled());
        assertTrue(settings.metrics().enabled());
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
