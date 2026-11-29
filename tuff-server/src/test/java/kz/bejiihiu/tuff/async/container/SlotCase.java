package kz.bejiihiu.tuff.async.container;

import java.util.ArrayList;
import java.util.List;
import kz.bejiihiu.tuff.parity.Seeded;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * One generated container scenario: the content a menu starts with and the content it moves to.
 *
 * <p>The cases are plain data so the same scenario can be replayed on two menus, or on one menu at a
 * time, without a generator in the middle.
 *
 * @param slots   number of slots, covering a single chest, a double chest, a custom 54 slot menu, a
 *                shulker and a single slot menu
 * @param initial content the menu and the client start with
 * @param target  content the menu moves to
 */
record SlotCase(int slots, List<ItemStack> initial, List<ItemStack> target) {

    private static final int[] SLOT_COUNTS = {27, 54, 54, 27, 1, 45};

    /**
     * Builds a case from one seeded stream.
     *
     * @param seeded per case stream
     * @return the case
     */
    static SlotCase generate(final Seeded seeded) {
        final int slots = SLOT_COUNTS[seeded.nextInt(SLOT_COUNTS.length)];
        final int fill = seeded.chance(25) ? 100 : seeded.chance(50) ? 0 : 50;
        final List<ItemStack> initial = new ArrayList<>(slots);
        for (int slot = 0; slot < slots; slot++) {
            initial.add(fill == 100 || fill == 50 && seeded.chance(50) ? randomStack(seeded) : ItemStack.EMPTY);
        }
        final List<ItemStack> target = new ArrayList<>(slots);
        for (final ItemStack stack : initial) {
            target.add(seeded.chance(35) ? randomStack(seeded) : stack.copy());
        }
        return new SlotCase(slots, List.copyOf(initial), List.copyOf(target));
    }

    /**
     * Moves a menu to the target content.
     *
     * @param menu menu to move
     */
    void applyTo(final DiffMenu menu) {
        for (int slot = 0; slot < this.slots; slot++) {
            menu.set(slot, this.target.get(slot));
        }
    }

    /**
     * Moves every slot to a stack of an item the generator never produces, so each slot really changes.
     *
     * @param menu menu to move
     */
    void fillAll(final DiffMenu menu) {
        for (int slot = 0; slot < this.slots; slot++) {
            menu.set(slot, new ItemStack(Items.DIRT, 1 + slot % 63));
        }
    }

    /**
     * Moves one slot to a stack nothing else in this case uses, simulating a tick that lands between the
     * capture and its apply.
     *
     * @param menu menu to move
     */
    void flipOne(final DiffMenu menu) {
        menu.set(this.slots / 2, new ItemStack(Items.BEDROCK, 3));
    }

    /**
     * Describes the case for a failure message.
     *
     * @return the description
     */
    String describe() {
        int filled = 0;
        int moved = 0;
        for (int slot = 0; slot < this.slots; slot++) {
            if (!this.initial.get(slot).isEmpty()) {
                filled++;
            }
            if (!ItemStack.matches(this.initial.get(slot), this.target.get(slot))) {
                moved++;
            }
        }
        return this.slots + " slots, " + filled + " filled, " + moved + " moved";
    }

    /**
     * Builds one stack out of the small pool the generator draws from.
     *
     * <p>The pool covers the three things the comparison looks at: the item, the count and the
     * components.
     *
     * @param seeded per case stream
     * @return the stack
     */
    private static ItemStack randomStack(final Seeded seeded) {
        return switch (seeded.nextInt(6)) {
            case 0 -> new ItemStack(Items.STONE, 1 + seeded.nextInt(64));
            case 1 -> new ItemStack(Items.OAK_LOG, 1 + seeded.nextInt(64));
            case 2 -> new ItemStack(Items.DIAMOND_SWORD);
            case 3 -> {
                final ItemStack named = new ItemStack(Items.PAPER, 1 + seeded.nextInt(16));
                named.set(DataComponents.CUSTOM_NAME, Component.literal("note " + seeded.nextInt(8)));
                yield named;
            }
            case 4 -> {
                final ItemStack damaged = new ItemStack(Items.DIAMOND_PICKAXE);
                damaged.set(DataComponents.DAMAGE, 1 + seeded.nextInt(1000));
                yield damaged;
            }
            default -> ItemStack.EMPTY;
        };
    }
}
