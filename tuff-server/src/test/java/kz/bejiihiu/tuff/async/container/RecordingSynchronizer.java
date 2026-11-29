package kz.bejiihiu.tuff.async.container;

import java.util.ArrayList;
import java.util.List;
import kz.bejiihiu.tuff.parity.ByteStream;
import net.minecraft.core.component.TypedDataComponent;
import net.minecraft.network.HashedPatchMap;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerSynchronizer;
import net.minecraft.world.inventory.RemoteSlot;
import net.minecraft.world.item.ItemStack;

/**
 * The synchronizer the tests record through.
 *
 * <p>It builds its packets the way {@code ServerPlayer}'s synchronizer does - container id, the menu's
 * own {@code incrementStateId()}, the slot and the stack - so the packet sequence a test sees is the
 * sequence the client would see, state ids included. Payloads are encoded with the production
 * {@link ContainerSetSlotEncoder}, which is what makes the comparison byte level instead of
 * object level.
 *
 * <p>The component hasher is a plain value hash. The client normally sends hashes of whole component
 * values, and any injective-enough function works for the parity question, because both sides of a
 * comparison use this same instance.
 */
final class RecordingSynchronizer implements ContainerSynchronizer {

    /**
     * Hash generator handed to the client-side slot projections.
     */
    static final HashedPatchMap.HashGenerator HASHER = TypedDataComponent::hashCode;

    private final List<ClientboundContainerSetSlotPacket> packets = new ArrayList<>();

    /**
     * Returns the hash generator this synchronizer's slots use.
     *
     * @return the generator
     */
    static HashedPatchMap.HashGenerator hasher() {
        return HASHER;
    }

    @Override
    public void sendInitialData(
        final AbstractContainerMenu container,
        final List<ItemStack> slotItems,
        final ItemStack carried,
        final int[] dataSlots
    ) {
        // the real synchronizer bumps the state id here as well, so the fixture does too
        container.incrementStateId();
    }

    @Override
    public void sendSlotChange(
        final AbstractContainerMenu container,
        final int slotIndex,
        final ItemStack itemStack
    ) {
        this.packets.add(new ClientboundContainerSetSlotPacket(
            container.containerId,
            container.incrementStateId(),
            slotIndex,
            itemStack
        ));
    }

    @Override
    public void sendCarriedChange(final AbstractContainerMenu container, final ItemStack itemStack) {
        throw new UnsupportedOperationException("the slot diff never touches the carried slot");
    }

    @Override
    public void sendDataChange(final AbstractContainerMenu container, final int id, final int value) {
        throw new UnsupportedOperationException("the slot diff never touches data slots");
    }

    @Override
    public RemoteSlot createSlot() {
        return new RemoteSlot.Synchronized(HASHER);
    }

    /**
     * Returns how many packets were recorded so far.
     *
     * @return the packet count
     */
    int count() {
        return this.packets.size();
    }

    /**
     * Takes everything recorded so far and encodes it.
     *
     * @param encoder encoder of the payloads
     * @return the payload stream, in send order
     * @throws NullPointerException if {@code encoder} is {@code null}
     */
    ByteStream drain(final ContainerSetSlotEncoder encoder) {
        final List<byte[]> payloads = new ArrayList<>(this.packets.size());
        for (final ClientboundContainerSetSlotPacket packet : this.packets) {
            payloads.add(encoder.encode(packet.getContainerId(), packet.getStateId(), packet.getSlot(), packet.getItem()));
        }
        this.packets.clear();
        return ByteStream.of(payloads);
    }

    /**
     * Throws away everything recorded so far.
     */
    void clear() {
        this.packets.clear();
    }
}
