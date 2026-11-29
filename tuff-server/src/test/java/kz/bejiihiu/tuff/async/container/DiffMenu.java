package kz.bejiihiu.tuff.async.container;

import com.google.common.base.Suppliers;
import java.time.Duration;
import java.util.function.Supplier;
import kz.bejiihiu.tuff.parity.ByteStream;
import net.minecraft.world.item.ItemStack;

/**
 * A menu under test, its recorder, and the two ways to tick it.
 *
 * <p>{@link #ticked()} runs the patched {@code broadcastChanges}, which captures, computes on the pool
 * and applies. {@link #vanillaTick()} runs vanilla's loop directly - {@code triggerSlotListeners} and
 * {@code synchronizeSlotToRemote} per slot, in order - which is the reference this whole feature is
 * judged against. Both go through the same recording synchronizer and the same production payload
 * encoder, so the two streams are comparable byte for byte.
 */
final class DiffMenu {

    /**
     * How long a test waits for a capture before it calls the case failed.
     */
    private static final Duration IN_FLIGHT_WAIT = Duration.ofSeconds(10L);

    private final SlotsMenu menu;
    private final RecordingSynchronizer recorder;

    private DiffMenu(final SlotsMenu menu, final RecordingSynchronizer recorder) {
        this.menu = menu;
        this.recorder = recorder;
    }

    /**
     * Creates a menu in the state a freshly opened container is in: the content of the case, projected
     * onto the client side.
     *
     * @param slotCase case to instantiate
     * @return the fixture
     */
    static DiffMenu of(final SlotCase slotCase) {
        final SlotsMenu menu = SlotsMenu.create(0, slotCase.slots());
        final RecordingSynchronizer recorder = new RecordingSynchronizer();
        // attaching the synchronizer creates the remote slots, exactly like opening the menu does
        menu.setSynchronizer(recorder);
        for (int slot = 0; slot < slotCase.slots(); slot++) {
            menu.set(slot, slotCase.initial().get(slot));
        }
        // and the client is told about that content, so its side matches ours
        menu.sendAllDataToRemote();
        recorder.clear();
        return new DiffMenu(menu, recorder);
    }

    /**
     * Writes one slot of the menu.
     *
     * @param slot  slot index
     * @param stack stack to put there
     */
    void set(final int slot, final ItemStack stack) {
        this.menu.set(slot, stack);
    }

    /**
     * Reads one slot of the menu.
     *
     * @param slot slot index
     * @return the stack in that slot
     */
    ItemStack get(final int slot) {
        return this.menu.get(slot);
    }

    /**
     * Returns the menu itself, for the tests that need its projections or its state id.
     *
     * @return the menu
     */
    SlotsMenu menu() {
        return this.menu;
    }

    /**
     * Runs one tick of the patched path.
     */
    void ticked() {
        this.menu.broadcastChanges();
    }

    /**
     * Runs one tick of vanilla's loop, called directly.
     *
     * @param encoder encoder of the payloads
     * @return what this tick sent
     */
    ByteStream vanillaTick(final ContainerSetSlotEncoder encoder) {
        for (int slot = 0; slot < this.menu.slots.size(); slot++) {
            final ItemStack current = this.menu.slots.get(slot).getItem();
            final Supplier<ItemStack> copy = Suppliers.memoize(current::copy);
            this.menu.triggerSlotListeners(slot, current, copy);
            this.menu.synchronizeSlotToRemote(slot, current, copy);
        }
        return this.recorder.drain(encoder);
    }

    /**
     * Takes everything sent since the last read.
     *
     * @param encoder encoder of the payloads
     * @return the payloads, in send order
     */
    ByteStream sent(final ContainerSetSlotEncoder encoder) {
        return this.recorder.drain(encoder);
    }

    /**
     * Waits for the capture this menu submitted.
     *
     * @return {@code true} when the capture finished
     */
    boolean awaitIdle() {
        try {
            return this.menu.tuffSlotSync.awaitIdle(IN_FLIGHT_WAIT);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
