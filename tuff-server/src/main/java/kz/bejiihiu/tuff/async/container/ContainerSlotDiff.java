package kz.bejiihiu.tuff.async.container;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * The pure half of the container slot diff: what the client is missing, computed off the region.
 *
 * <p>One capture is a list of slots, each carrying the copy of the stack the region saw and the copy of
 * what the client is believed to have. Comparing the two is
 * {@link ItemStack#matches(ItemStack, ItemStack)} - item identity, count and every component - which is
 * the same comparison {@code AbstractContainerMenu.synchronizeSlotToRemote} does today, just on a
 * compute worker instead of inside the tick.
 *
 * <p>Nothing here reads a world, an entity or a live slot: the inputs are copies, the output is data.
 * That is what makes the whole class safe to run on a worker and what lets the parity gate compare it
 * with the synchronous path on exactly the same inputs.
 */
public final class ContainerSlotDiff {

    private ContainerSlotDiff() {
    }

    /**
     * One slot as the region saw it.
     *
     * @param slot   slot index in the menu
     * @param local  copy of the stack the menu holds
     * @param remote copy of what the client is believed to have, or {@code null} when it is known to
     *               differ
     */
    public record SlotSnapshot(int slot, ItemStack local, @Nullable ItemStack remote) {
    }

    /**
     * One packet worth of work.
     *
     * @param slot    slot to send
     * @param stack   stack to send, the captured copy
     * @param payload encoded {@code ClientboundContainerSetSlotPacket}
     */
    public record Update(int slot, ItemStack stack, byte[] payload) {
    }

    /**
     * Computes the updates one capture needs, in slot order.
     *
     * <p>The state id of the k-th update is predicted as {@code (stateId + k) & 0x7FFF}, because
     * {@code incrementStateId} bumps the menu's counter once per packet sent and the region applies the
     * updates in this order. The capture is only applied while the counter still equals the captured
     * value, so the prediction is exact or the result is dropped.
     *
     * @param containerId id of the open menu
     * @param stateId     state id the menu had when the capture was taken
     * @param slots       captured slots, in slot order
     * @param encoder     encoder of the packet payload
     * @return the updates to send, empty when the client is already in sync
     */
    public static List<Update> compare(
        final int containerId,
        final int stateId,
        final List<SlotSnapshot> slots,
        final ContainerSetSlotEncoder encoder
    ) {
        final List<Update> updates = new ArrayList<>(slots.size());
        int ordinal = 0;
        for (final SlotSnapshot snapshot : slots) {
            final @Nullable ItemStack remote = snapshot.remote();
            if (remote != null && ItemStack.matches(remote, snapshot.local())) {
                continue;
            }
            ordinal++;
            final int packetStateId = stateId + ordinal & 0x7FFF;
            updates.add(new Update(
                snapshot.slot(),
                snapshot.local(),
                encoder.encode(containerId, packetStateId, snapshot.slot(), snapshot.local())
            ));
        }
        return updates;
    }

    /**
     * Sums the payload bytes of a list of updates.
     *
     * @param updates updates to measure
     * @return the total number of bytes
     */
    public static long payloadBytes(final List<Update> updates) {
        long total = 0L;
        for (final Update update : updates) {
            total += update.payload().length;
        }
        return total;
    }
}
