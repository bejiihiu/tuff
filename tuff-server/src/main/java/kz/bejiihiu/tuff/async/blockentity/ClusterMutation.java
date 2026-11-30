package kz.bejiihiu.tuff.async.blockentity;

import net.minecraft.world.item.ItemStack;

/**
 * One step of a hopper timeline.
 *
 * <p>The log is ordered: a hopper that writes into another hopper is followed by the tick of the
 * receiver, and the receiver reads what the first one wrote. A timeline that only carried end state
 * per member would lose exactly that intermediate value.
 *
 * <p>Every item write carries the stack it expects to find. The apply path checks that expectation
 * before it writes, so a mutation that slipped past the region fingerprint (a plugin calling
 * {@code getItem(slot).setCount} directly, which never calls {@code setChanged}) cannot overwrite an
 * item that is not the one the model planned for.
 */
sealed interface ClusterMutation permits ClusterMutation.SlotWrite, ClusterMutation.CountWrite,
    ClusterMutation.StateWrite, ClusterMutation.Changed {

    /**
     * Replaces a whole slot, the way vanilla's {@code setItem} does.
     *
     * @param container container id inside the cluster
     * @param slot      slot of that container
     * @param expected  stack the slot must hold before the write
     * @param value     stack the model produced, handed to the live container
     */
    record SlotWrite(int container, int slot, ItemStack expected, ItemStack value) implements ClusterMutation {
    }

    /**
     * Grows or shrinks a stack in place, the way vanilla's {@code grow} and {@code shrink} do.
     *
     * @param container container id inside the cluster
     * @param slot      slot of that container
     * @param expected  stack the slot must hold before the write
     * @param count     count after the write
     */
    record CountWrite(int container, int slot, ItemStack expected, int count) implements ClusterMutation {
    }

    /**
     * Writes the two fields a hopper tick writes: its cooldown and its tick time.
     *
     * @param member                  member index in ticker order
     * @param cooldown                cooldown after the write
     * @param tickedGameTime          tick time after the write
     * @param expectedCooldown        cooldown the member must hold before the write
     * @param expectedTickedGameTime  tick time the member must hold before the write
     */
    record StateWrite(
        int member,
        int cooldown,
        long tickedGameTime,
        int expectedCooldown,
        long expectedTickedGameTime
    ) implements ClusterMutation {
    }

    /**
     * Tells a live container that its contents moved, through the same mutator vanilla uses.
     *
     * @param container container id inside the cluster
     * @param half      minus one for the whole container, zero or one for one half of a double chest
     */
    record Changed(int container, int half) implements ClusterMutation {
    }
}
