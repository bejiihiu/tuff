package kz.bejiihiu.tuff.async.container;

import java.util.List;
import kz.bejiihiu.tuff.compute.ComputeTask;

/**
 * The body that runs on a compute worker: compare one capture and encode what has to be sent.
 *
 * <p>Everything it needs is in the constructor and immutable - copies of the stacks, the container id,
 * the state id and the encoder. It reads no world, writes nothing shared and returns a list, which is
 * the whole contract a compute task has to honour.
 */
final class ContainerSlotDiffTask implements ComputeTask<List<ContainerSlotDiff.Update>> {

    private final int containerId;
    private final int stateId;
    private final List<ContainerSlotDiff.SlotSnapshot> slots;
    private final ContainerSetSlotEncoder encoder;

    /**
     * Creates the body of one capture.
     *
     * @param containerId id of the menu the capture belongs to
     * @param stateId     state id the menu had when the capture was taken
     * @param slots       captured slots, in slot order
     * @param encoder     encoder of the packet payloads
     */
    ContainerSlotDiffTask(
        final int containerId,
        final int stateId,
        final List<ContainerSlotDiff.SlotSnapshot> slots,
        final ContainerSetSlotEncoder encoder
    ) {
        this.containerId = containerId;
        this.stateId = stateId;
        this.slots = slots;
        this.encoder = encoder;
    }

    @Override
    public List<ContainerSlotDiff.Update> execute() {
        return ContainerSlotDiff.compare(this.containerId, this.stateId, this.slots, this.encoder);
    }
}
