package kz.bejiihiu.tuff.async.container;

import java.util.ArrayList;
import java.util.List;
import kz.bejiihiu.tuff.parity.Seeded;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * One generated container scenario: the content a menu starts with and the content it moves to, tick
 * by tick.
 *
 * <p>The cases are plain data so the same scenario can be replayed on two menus, or on one menu at a
 * time, without a generator in the middle.
 *
 * <p>A scenario is a sequence, not a single change, because the path under test is a pipeline: the
 * capture of one broadcast is applied by the next one. A scenario of one change cannot tell a correct
 * pipeline from one that re-sends the applied packet one broadcast later - both send one packet in the
 * first few broadcasts. What exposes the difference is a tick after the apply, which is why every case
 * runs {@link #TICKS} of them.
 *
 * @param slots   number of slots, covering a single chest, a double chest, a custom 54 slot menu, a
 *                shulker and a single slot menu
 * @param initial content the menu and the client start with
 * @param ticks   content after each tick, in order; {@link #TICKS} entries, entries may repeat when a
 *                tick changed nothing
 */
record SlotCase(int slots, List<ItemStack> initial, List<List<ItemStack>> ticks) {

    /**
     * Broadcasts every case runs. Twenty is past the point where a one broadcast delay has converged,
     * so a re-send of an applied packet has to show up as an extra packet.
     */
    static final int TICKS = 20;

    /**
     * Share of the slots that moves over the whole sequence, in percent. The rest of the slots are
     * content the client already has, which a correct pipeline never sends.
     */
    private static final int MOVING_SHARE = 35;

    private static final int[] SLOT_COUNTS = {27, 54, 54, 27, 1, 45};

    /**
     * Builds a case from one seeded stream.
     *
     * <p>Each tick owns a disjoint slice of the slots that move, so no slot changes twice in one
     * sequence. That is not a convenience: a slot that moves again before its packet was applied is a
     * stale result, the region correctly sends the newer value instead, and the intermediate value
     * legitimately never reaches the client. Such a case says nothing about the ordering under test and
     * would only make the byte comparison fail for the right reason at the wrong place.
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
        final List<List<ItemStack>> ticks = new ArrayList<>(TICKS);
        // a tenth of the cases move nothing at all: a quiet menu must stay quiet for the whole sequence
        final int moving = seeded.chance(10) ? 0 : Math.max(1, slots * MOVING_SHARE / 100);
        final int[] order = shuffled(slots, seeded);
        List<ItemStack> state = List.copyOf(initial);
        for (int tick = 0; tick < TICKS; tick++) {
            final int from = moving * tick / TICKS;
            final int to = moving * (tick + 1) / TICKS;
            if (to > from) {
                final List<ItemStack> next = new ArrayList<>(state);
                for (int index = from; index < to; index++) {
                    next.set(order[index], randomStack(seeded));
                }
                state = List.copyOf(next);
            }
            ticks.add(state);
        }
        return new SlotCase(slots, List.copyOf(initial), List.copyOf(ticks));
    }

    /**
     * Builds a case whose content never changes.
     *
     * <p>Used by the sequence tests that move slots themselves, tick by tick, because they need to say
     * exactly which slot moves when.
     *
     * @param slots   number of slots
     * @param initial content the menu and the client start with
     * @return the case
     */
    static SlotCase idle(final int slots, final List<ItemStack> initial) {
        final List<ItemStack> content = List.copyOf(initial);
        return new SlotCase(slots, content, List.of(content));
    }

    /**
     * Moves a menu to the content of one tick.
     *
     * @param menu menu to move
     * @param tick tick index, from zero
     */
    void applyTo(final DiffMenu menu, final int tick) {
        final List<ItemStack> target = this.ticks.get(tick);
        for (int slot = 0; slot < this.slots; slot++) {
            menu.set(slot, target.get(slot));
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
        final List<ItemStack> last = this.ticks.getLast();
        for (int slot = 0; slot < this.slots; slot++) {
            if (!this.initial.get(slot).isEmpty()) {
                filled++;
            }
            if (!ItemStack.matches(this.initial.get(slot), last.get(slot))) {
                moved++;
            }
        }
        return this.slots + " slots, " + filled + " filled, " + moved + " moved";
    }

    /**
     * Returns the slot order the sequence moves in.
     *
     * @param slots  number of slots
     * @param seeded per case stream
     * @return the shuffled slot indices
     */
    private static int[] shuffled(final int slots, final Seeded seeded) {
        final int[] order = new int[slots];
        for (int slot = 0; slot < slots; slot++) {
            order[slot] = slot;
        }
        for (int index = slots - 1; index > 0; index--) {
            final int other = seeded.nextInt(index + 1);
            final int swap = order[index];
            order[index] = order[other];
            order[other] = swap;
        }
        return order;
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
