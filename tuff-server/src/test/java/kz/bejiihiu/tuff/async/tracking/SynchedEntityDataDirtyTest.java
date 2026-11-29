package kz.bejiihiu.tuff.async.tracking;

import java.util.List;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SyncedDataHolder;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.bukkit.support.environment.AllFeatures;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The dirty capture of synched entity data, on the real class rather than on a model of it.
 *
 * <p>{@code packDirty()} is "take and clear": it hands the values over and wipes the flags in the same
 * call. That is fine for the synchronous send, where the packet is built two lines later, and fatal for
 * an offload, where the values may be handed to a worker that never answers. The two methods added for
 * the tracker therefore split the two halves - peek keeps the flags, clear removes only the marks the
 * plan carried - and this class is the proof that a dropped plan costs nothing and a late clear does not
 * erase a newer write.
 */
@AllFeatures
@DisplayName("synched entity data dirty capture")
class SynchedEntityDataDirtyTest {

    private static final EntityDataAccessor<Integer> COUNT =
        SynchedEntityData.defineId(Holder.class, EntityDataSerializers.INT);

    private static final EntityDataAccessor<String> NAME =
        SynchedEntityData.defineId(Holder.class, EntityDataSerializers.STRING);

    private static final EntityDataAccessor<ItemStack> STACK =
        SynchedEntityData.defineId(Holder.class, EntityDataSerializers.ITEM_STACK);

    @Test
    @DisplayName("peeking does not consume the flags, so the same values can be captured twice")
    void peekDoesNotConsume() {
        final SynchedEntityData data = data();
        data.set(COUNT, 5);

        assertTrue(data.isDirty(), "a write marks the data dirty");
        assertEquals(1, values(data.peekDirty()).size(), "the write is visible");
        assertTrue(data.isDirty(), "peeking must not clear the flag");
        assertEquals(List.of(5), values(data.peekDirty()), "and it can be peeked again");

        assertEquals(List.of(5), packed(data.packDirty()), "the vanilla path still takes the value");
        assertFalse(data.isDirty(), "and still clears the flag");
    }

    @Test
    @DisplayName("a capture that is thrown away is captured again on the next tick")
    void droppedCaptureLosesNothing() {
        final SynchedEntityData data = data();
        data.set(COUNT, 5);

        final @Nullable List<SynchedEntityData.DirtyValue> dropped = data.peekDirty();
        assertNotNull(dropped, "the capture exists");
        // the plan never came back: nothing was cleared
        final @Nullable List<SynchedEntityData.DirtyValue> next = data.peekDirty();
        assertEquals(List.of(5), values(next), "the next capture still carries the value");
        assertEquals(1L, dropped.getFirst().stamp(), "the first write is the first mark");
        assertEquals(dropped.getFirst().stamp(), next.getFirst().stamp(), "unchanged between captures");
    }

    @Test
    @DisplayName("clearing a capture leaves a value that was written again dirty")
    void aWriteBetweenCaptureAndClearSurvives() {
        final SynchedEntityData data = data();
        data.set(COUNT, 5);
        final List<SynchedEntityData.DirtyValue> captured = data.peekDirty();

        // the entity wrote again while the plan was in flight, which is the ordinary case
        data.set(COUNT, 9);
        data.clearDirty(captured);

        assertTrue(data.isDirty(), "the newer write is still pending");
        assertEquals(List.of(9), values(data.peekDirty()), "and it is the newer value");
    }

    @Test
    @DisplayName("clearing one capture leaves the values of the other one")
    void clearOnlyWhatWasCaptured() {
        final SynchedEntityData data = data();
        data.set(COUNT, 5);
        final List<SynchedEntityData.DirtyValue> first = data.peekDirty();
        data.set(NAME, "tuff");
        final List<SynchedEntityData.DirtyValue> second = data.peekDirty();
        assertEquals(2, second.size(), "the second capture has both");

        data.clearDirty(first);
        assertEquals(List.of("tuff"), values(data.peekDirty()), "only the second write is left");
        data.clearDirty(data.peekDirty());
        assertFalse(data.isDirty(), "and an empty clear leaves nothing");
        assertNull(data.peekDirty(), "a clean entity captures nothing");
    }

    @Test
    @DisplayName("an item stack is copied at capture time, so a later mutation is not seen")
    void itemStacksAreCopied() {
        final SynchedEntityData data = data();
        final ItemStack live = new ItemStack(Items.STONE, 1);
        data.set(STACK, live);

        final List<SynchedEntityData.DirtyValue> captured = data.peekDirty();
        live.setCount(64);

        final ItemStack copied = (ItemStack) captured.getFirst().value().value();
        assertEquals(1, copied.getCount(), "the capture holds the stack as it was");
        assertEquals(64, data.get(STACK).getCount(), "the entity moved on");
    }

    @Test
    @DisplayName("the vanilla take-and-clear still clears everything")
    void packDirtyStillClearsEverything() {
        final SynchedEntityData data = data();
        data.set(COUNT, 1);
        data.set(NAME, "both");

        assertEquals(2, packed(data.packDirty()).size(), "both values come out");
        assertFalse(data.isDirty(), "and the data is clean");
        assertNull(data.peekDirty(), "the tracker sees nothing to capture");
    }

    private static SynchedEntityData data() {
        return new SynchedEntityData.Builder(new Holder())
            .define(COUNT, 0)
            .define(NAME, "")
            .define(STACK, ItemStack.EMPTY)
            .build();
    }

    private static List<?> values(final @Nullable List<SynchedEntityData.DirtyValue> captured) {
        return captured == null ? List.of() : captured.stream().map(value -> value.value().value()).toList();
    }

    private static List<?> packed(final @Nullable List<SynchedEntityData.DataValue<?>> captured) {
        return captured == null ? List.of() : captured.stream().map(SynchedEntityData.DataValue::value).toList();
    }

    /**
     * Minimal holder: the synched data only asks it to react to a write, and this one does not care.
     */
    private static final class Holder implements SyncedDataHolder {

        @Override
        public void onSyncedDataUpdated(final EntityDataAccessor<?> accessor) {
        }

        @Override
        public void onSyncedDataUpdated(final List<SynchedEntityData.DataValue<?>> updatedItems) {
        }
    }
}
