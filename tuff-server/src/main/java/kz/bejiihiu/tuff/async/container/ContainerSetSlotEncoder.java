package kz.bejiihiu.tuff.async.container;

import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.util.Objects;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.world.item.ItemStack;

/**
 * Turns one container slot update into the bytes the client will receive.
 *
 * <p>This is the same codec the network pipeline uses, bound once to a registry access, so the bytes a
 * compute worker produces are the bytes the connection would have written: the packet id varint, the
 * container id, the state id, the slot and the item stack, in that order. The parity gate compares
 * exactly these bytes between the synchronous path and the offloaded one.
 *
 * <p>A codec is immutable and only reads frozen registries, so one instance is safe to share between
 * region threads and compute workers. Buffers are unpooled and released by this class, so a worker
 * never touches a pooled allocator another thread owns.
 */
public final class ContainerSetSlotEncoder {

    private final ProtocolInfo<ClientGamePacketListener> protocol;

    /**
     * Binds the clientbound game protocol to one registry access.
     *
     * @param registries frozen registries of the running server, used to resolve item and component ids
     * @throws NullPointerException if {@code registries} is {@code null}
     */
    public ContainerSetSlotEncoder(final RegistryAccess registries) {
        Objects.requireNonNull(registries, "registries");
        this.protocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(registries));
    }

    /**
     * Encodes one container set slot packet.
     *
     * <p>The stack is not read from any live slot: the caller hands over the copy it captured, so a
     * mutation on the region thread after the capture cannot leak into the payload.
     *
     * @param containerId id of the open menu
     * @param stateId     state id the packet carries
     * @param slot        slot index
     * @param stack       stack the slot is being set to
     * @return the encoded payload
     */
    public byte[] encode(final int containerId, final int stateId, final int slot, final ItemStack stack) {
        final ClientboundContainerSetSlotPacket packet =
            new ClientboundContainerSetSlotPacket(containerId, stateId, slot, stack);
        final FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            this.protocol.codec().encode(buffer, packet);
            return ByteBufUtil.getBytes(buffer);
        } finally {
            buffer.release();
        }
    }
}
