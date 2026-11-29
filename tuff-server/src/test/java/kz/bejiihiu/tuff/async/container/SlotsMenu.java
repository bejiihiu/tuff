package kz.bejiihiu.tuff.async.container;

import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.bukkit.inventory.InventoryView;

/**
 * A menu with a plain container behind it, for tests that only care about the slot list.
 *
 * <p>The slot diff lives in {@code AbstractContainerMenu} and knows nothing about chests, shulkers or
 * custom menus beyond the number of slots and the slots themselves. This fixture is exactly that: N
 * slots over a {@code SimpleContainer}, so a case can say "54 slots, half of them full" without a
 * player, a level or a block.
 *
 * <p>It is never clicked: moving stacks between slots needs an inventory and a player, which is the one
 * thing the sync path under test does not touch.
 */
final class SlotsMenu extends AbstractContainerMenu {

    private final SimpleContainer container;

    private SlotsMenu(final int containerId, final int size) {
        super(null, containerId);
        this.container = new SimpleContainer(size);
        for (int slot = 0; slot < size; slot++) {
            this.addSlot(new Slot(this.container, slot, 0, 0));
        }
    }

    /**
     * Creates a menu with the given number of slots.
     *
     * @param containerId container id the packets carry
     * @param size        number of slots
     * @return the menu
     */
    static SlotsMenu create(final int containerId, final int size) {
        return new SlotsMenu(containerId, size);
    }

    /**
     * Writes one slot of the backing container.
     *
     * @param slot  slot index
     * @param stack stack to put there
     */
    void set(final int slot, final ItemStack stack) {
        this.container.setItem(slot, stack);
    }

    /**
     * Reads one slot of the backing container.
     *
     * @param slot slot index
     * @return the stack in that slot
     */
    ItemStack get(final int slot) {
        return this.container.getItem(slot);
    }

    /**
     * Returns how many slots the menu has.
     *
     * @return the slot count
     */
    int size() {
        return this.container.getContainerSize();
    }

    @Override
    public ItemStack quickMoveStack(final Player player, final int slotIndex) {
        throw new UnsupportedOperationException("this fixture is never clicked");
    }

    @Override
    public boolean stillValid(final Player player) {
        // the sync path never asks; a real menu checks the block or the distance
        return true;
    }

    @Override
    public InventoryView getBukkitView() {
        throw new UnsupportedOperationException("this fixture has no Bukkit view");
    }
}
