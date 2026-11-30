package kz.bejiihiu.tuff.compute.bootstrap;

import java.util.List;
import kz.bejiihiu.tuff.async.blockentity.BlockEntityClusters;
import kz.bejiihiu.tuff.threads.relief.ReliefTrigger;
import kz.bejiihiu.tuff.threads.relief.ReliefTriggerSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bootstrap has to arm the shipped relief unit, not only the trigger.
 *
 * <p>The cluster gates register the unit on their own trigger, so deleting the
 * {@code BlockEntityClusters.registerRelief(trigger)} line from the bootstrap would leave every one of
 * them green, and only the smoke log would notice. The test drives the production method that arms the
 * trigger - a full {@code CraftServer} cannot be built in a unit test - and reads the snapshot the
 * command report prints.
 */
@DisplayName("relief trigger wiring")
class ReliefTriggerWiringTest {

    @AfterEach
    void disarm() {
        ComputeBootstrap.stopReliefTrigger();
    }

    @Test
    @DisplayName("arming the trigger registers the hopper cluster planner")
    void theBootstrapRegistersTheClusterUnit() {
        final ReliefTrigger trigger = ComputeBootstrap.startReliefTrigger();

        final ReliefTriggerSnapshot snapshot = trigger.snapshot();
        assertEquals(List.of(BlockEntityClusters.reliefUnit().id()), snapshot.unitIds(),
            "the armed trigger must carry exactly the hopper cluster planner");
        assertEquals(1, snapshot.registeredUnits());
        assertTrue(snapshot.enabled(), "the trigger is always on; a window does nothing without overruns");
    }
}
