package kz.bejiihiu.tuff.compute.internal.engine.impl;

import java.time.Duration;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The lane configuration model validates itself before the engine sees it. There is no switch left to
 * turn the lane off: only its ceilings and thresholds are configurable, so this pins the shipped
 * numbers and the rejections.
 */
class ComputeSettingsLanesTest {

    @Test
    void defaultsCarryTheShippedLaneCeilings() {
        final ComputeSettings.Lanes.Virtual virtual = ComputeSettings.Lanes.defaults().virtual();
        assertEquals(64, virtual.maxConcurrent());
        assertEquals(Duration.ofMillis(50L), virtual.spillWait());
        assertEquals(64, virtual.spillQueueDepth());
    }

    @Test
    void invalidVirtualOptionsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ComputeSettings.Lanes.Virtual(0, Duration.ZERO, 0));
        assertThrows(IllegalArgumentException.class, () -> new ComputeSettings.Lanes.Virtual(
            1, Duration.ofMillis(-1L), 0));
        assertThrows(IllegalArgumentException.class, () -> new ComputeSettings.Lanes.Virtual(1, Duration.ZERO, -1));
    }

    @Test
    void canonicalSettingsKeepTheLanesTheyWereGiven() {
        final ComputeSettings defaults = ComputeSettings.defaults();
        final ComputeSettings.Lanes lanes = new ComputeSettings.Lanes(
            new ComputeSettings.Lanes.Virtual(8, Duration.ofMillis(5L), 4)
        );
        final ComputeSettings withLanes = new ComputeSettings(
            defaults.workers(),
            defaults.queue(),
            defaults.scheduling(),
            defaults.consumers(),
            defaults.metrics(),
            defaults.adaptive(),
            lanes,
            defaults.shutdownGracePeriod()
        );
        assertEquals(lanes, withLanes.lanes());
        assertEquals(8, withLanes.lanes().virtual().maxConcurrent());
    }
}
