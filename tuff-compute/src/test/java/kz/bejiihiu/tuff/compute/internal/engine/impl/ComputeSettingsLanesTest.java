package kz.bejiihiu.tuff.compute.internal.engine.impl;

import java.time.Duration;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The lane configuration model validates itself before the engine sees it, and the lane cannot be
 * switched off: only its ceilings and thresholds are configurable.
 */
class ComputeSettingsLanesTest {

    @Test
    void defaultsRouteLowAndSpillNormal() {
        final ComputeSettings.Lanes.Virtual virtual = ComputeSettings.Lanes.defaults().virtual();
        assertTrue(virtual.enabled());
        assertTrue(virtual.lowPriority());
        assertTrue(virtual.servesLow());
        assertTrue(virtual.normalSpill());
        assertTrue(virtual.allowsSpill());
        assertTrue(virtual.maxConcurrent() >= 1);
        assertTrue(virtual.spillQueueDepth() >= 0);
    }

    @Test
    void removedLaneSwitchesCannotTakeTheLaneAway() {
        // the old "no virtual lane" shape still exists as a deprecated alias, and it must answer the
        // always-on routing: a leftover call site cannot reintroduce a platform-only deployment
        final ComputeSettings.Lanes.Virtual virtual = ComputeSettings.Lanes.withoutVirtual().virtual();
        assertTrue(virtual.enabled());
        assertTrue(virtual.servesLow());
        assertTrue(virtual.allowsSpill());

        final ComputeSettings.Lanes.Virtual passedFalse = new ComputeSettings.Lanes.Virtual(
            false, false, false, 16, Duration.ZERO, 0);
        assertTrue(passedFalse.enabled());
        assertTrue(passedFalse.servesLow());
        assertTrue(passedFalse.allowsSpill());
        assertEquals(16, passedFalse.maxConcurrent());
    }

    @Test
    void invalidVirtualOptionsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ComputeSettings.Lanes.Virtual(0, Duration.ZERO, 0));
        assertThrows(IllegalArgumentException.class, () -> new ComputeSettings.Lanes.Virtual(
            1, Duration.ofMillis(-1L), 0));
        assertThrows(IllegalArgumentException.class, () -> new ComputeSettings.Lanes.Virtual(1, Duration.ZERO, -1));
    }

    @Test
    void legacySettingsConstructorUsesDefaultLanes() {
        final ComputeSettings defaults = ComputeSettings.defaults();
        final ComputeSettings legacy = new ComputeSettings(
            false,
            defaults.workers(),
            defaults.queue(),
            defaults.scheduling(),
            defaults.consumers(),
            defaults.metrics(),
            defaults.adaptive(),
            defaults.shutdownGracePeriod()
        );
        assertEquals(ComputeSettings.Lanes.defaults(), legacy.lanes());
        assertTrue(legacy.enabled(), "the removed switch cannot disable the engine");
    }
}
