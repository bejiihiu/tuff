package kz.bejiihiu.tuff.async.blockentity;

import ca.spottedleaf.moonrise.common.util.TickThread;
import kz.bejiihiu.tuff.async.blockentity.HopperParkMetrics.WakeReason;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The guard set of the park, one situation per case, and the ownership rule.
 *
 * <p>Each case answers the same question - would this hopper sleep - and the point of the table is that
 * every case where vanilla would do work answers no. The interesting ones are the four that look
 * harmless and are not: a full hopper over air (an entity container and the level random), a full
 * hopper over a composter (a container with no block entity, so no change notification), an empty
 * hopper over air (an item above the lid never calls {@code entityInside}), and a hopper with a loot
 * table (reading its state would unpack a whole inventory behind the park's back).
 *
 * <p>The wake cases are the other half: a park nobody can wake is a hopper that stops forever.
 */
@AllFeatures
@DisplayName("hopper park guards")
class HopperParkGuardTest {

    private static final BlockPos HOPPER = new BlockPos(4, 4, 4);
    private static final BlockPos STORAGE = new BlockPos(4, 3, 4);
    private static final BlockPos ABOVE = new BlockPos(4, 5, 4);

    @AfterEach
    void restoreOwnership() {
        HopperPark.ownership = TickThread::isTickThreadFor;
    }

    @Test
    @DisplayName("a full hopper over a full chest sleeps as full")
    void fullOverFullChest() {
        final HopperFarm farm = pair(64, 64);
        assertTrue(farm.skips(HOPPER), "a full hopper over a full chest has nothing to do");
        assertEquals(HopperPark.PARKED_FULL, farm.parkState(HOPPER));
    }

    @Test
    @DisplayName("a full hopper over a full furnace sleeps as full")
    void fullOverFullFurnace() {
        final HopperFarm farm = new HopperFarm();
        farm.fill(farm.hopper(HOPPER, Direction.DOWN, true), 64);
        farm.furnace(STORAGE, 64, 64);
        assertTrue(farm.skips(HOPPER), "the furnace input is full, so the hopper cannot push");
        assertEquals(HopperPark.PARKED_FULL, farm.parkState(HOPPER));
    }

    @Test
    @DisplayName("a full hopper with room in front of it keeps ticking")
    void fullOverEmptyChest() {
        final HopperFarm farm = pair(64, 0);
        assertFalse(farm.skips(HOPPER), "the chest has room");
        assertEquals(HopperPark.TICKING, farm.parkState(HOPPER));
    }

    @Test
    @DisplayName("a hopper full up to one item keeps ticking")
    void fullButOneItemShort() {
        final HopperFarm farm = new HopperFarm();
        final HopperBlockEntity hopper = farm.hopper(HOPPER, Direction.DOWN, true);
        for (int slot = 1; slot < hopper.getContainerSize(); slot++) {
            hopper.setItem(slot, new ItemStack(Items.COBBLESTONE, 64));
        }
        hopper.setItem(0, new ItemStack(Items.COBBLESTONE, 63));
        farm.chest(STORAGE, 64, 27);
        assertFalse(farm.skips(HOPPER), "one slot has room, so vanilla would read a destination to push into");
    }

    @Test
    @DisplayName("a full hopper over air keeps ticking")
    void fullOverAir() {
        final HopperFarm farm = new HopperFarm();
        farm.fill(farm.hopper(HOPPER, Direction.DOWN, true), 64);
        final int lookups = farm.entityLookups();
        assertFalse(farm.skips(HOPPER), "there is no block entity in front of the hopper");
        assertEquals(lookups, farm.entityLookups(), "the park decision must not look for entities");
    }

    @Test
    @DisplayName("a full hopper over a composter keeps ticking")
    void fullOverComposter() {
        final HopperFarm farm = new HopperFarm();
        farm.fill(farm.hopper(HOPPER, Direction.DOWN, true), 64);
        farm.setState(STORAGE, Blocks.COMPOSTER.defaultBlockState());
        assertFalse(farm.skips(HOPPER), "a composter has no block entity, so nothing would wake the hopper");
    }

    @Test
    @DisplayName("an empty hopper under an empty chest sleeps as empty")
    void emptyUnderEmptyChest() {
        final HopperFarm farm = new HopperFarm();
        farm.hopper(HOPPER, Direction.DOWN, true);
        farm.chest(ABOVE, 0, 27);
        assertTrue(farm.skips(HOPPER), "the chest above is empty, so the pull cannot move anything");
        assertEquals(HopperPark.PARKED_EMPTY, farm.parkState(HOPPER));
    }

    @Test
    @DisplayName("an empty hopper under a chest with items keeps ticking")
    void emptyUnderFilledChest() {
        final HopperFarm farm = new HopperFarm();
        farm.hopper(HOPPER, Direction.DOWN, true);
        farm.chest(ABOVE, 64, 27);
        assertFalse(farm.skips(HOPPER), "the chest above has something to pull");
    }

    @Test
    @DisplayName("an empty hopper over air keeps ticking")
    void emptyOverAir() {
        final HopperFarm farm = new HopperFarm();
        farm.hopper(HOPPER, Direction.DOWN, true);
        assertFalse(farm.skips(HOPPER), "a hopper over air reads item entities every tick");
    }

    @Test
    @DisplayName("a hopper switched off by redstone keeps ticking")
    void disabledHopper() {
        final HopperFarm farm = pair(64, 64);
        farm.setState(HOPPER, farm.stateAt(HOPPER).setValue(HopperBlock.ENABLED, false));
        assertFalse(farm.skips(HOPPER), "a disabled hopper is not parked, vanilla does not tick it either");
    }

    @Test
    @DisplayName("a hopper on a cooldown keeps ticking")
    void cooldownHopper() {
        final HopperFarm farm = pair(64, 64);
        farm.hopperAt(HOPPER).setCooldown(5);
        assertFalse(farm.skips(HOPPER), "the cooldown countdown is state vanilla would still advance");
    }

    @Test
    @DisplayName("a hopper with a loot table keeps ticking")
    void lootTableHopper() {
        final HopperFarm farm = pair(64, 64);
        farm.hopperAt(HOPPER).setLootTable(
            ResourceKey.create(Registries.LOOT_TABLE, Identifier.parse("minecraft:chests/simple_dungeon")), 4242L
        );
        assertFalse(farm.skips(HOPPER), "reading the full state would unpack the table");
    }

    @Test
    @DisplayName("a hopper with a check interval above one keeps ticking")
    void configuredCheckInterval() {
        final HopperFarm farm = pair(64, 64);
        farm.hopperCheck(3);
        assertFalse(farm.skips(HOPPER), "vanilla already sleeps this hopper on its own cooldown");
    }

    @Test
    @DisplayName("a hopper woken by its destination pushes again in that tick")
    void destinationWake() {
        final HopperFarm farm = pair(64, 64);
        farm.tick(true);
        assertEquals(HopperPark.PARKED_FULL, farm.parkState(HOPPER));

        final HopperParkMetrics.Snapshot before = HopperParkMetrics.snapshot();
        final Container chest = farm.containerAt(STORAGE);
        chest.setItem(0, ItemStack.EMPTY);
        chest.setChanged();
        farm.tick(true);

        assertEquals(
            1L,
            HopperFarm.since(before, HopperParkMetrics.snapshot()).wakes().getOrDefault(WakeReason.DESTINATION, 0L),
            "the freed slot is a destination wake"
        );
        assertEquals(26 * 64 + 1, HopperFarm.items(farm.containerAt(STORAGE)), "the hopper pushed one item");
        assertEquals(64 * 4 + 63, HopperFarm.items(farm.hopperAt(HOPPER)), "the hopper gave exactly one item away");
    }

    @Test
    @DisplayName("a hopper woken by redstone runs vanilla, and parks again when it is switched back on")
    void disabledWake() {
        final HopperFarm farm = pair(64, 64);
        farm.tick(true);
        assertEquals(HopperPark.PARKED_FULL, farm.parkState(HOPPER));

        final HopperParkMetrics.Snapshot before = HopperParkMetrics.snapshot();
        farm.setState(HOPPER, farm.stateAt(HOPPER).setValue(HopperBlock.ENABLED, false));
        farm.tick(true);

        assertEquals(
            1L,
            HopperFarm.since(before, HopperParkMetrics.snapshot()).wakes().getOrDefault(WakeReason.DISABLED, 0L),
            "the hopper woke because it was switched off"
        );
        assertEquals(HopperPark.TICKING, farm.parkState(HOPPER), "a disabled hopper stays on the vanilla path");

        farm.setState(HOPPER, farm.stateAt(HOPPER).setValue(HopperBlock.ENABLED, true));
        farm.tick(true);
        assertEquals(HopperPark.PARKED_FULL, farm.parkState(HOPPER), "switching it back on makes it a park candidate again");
    }

    @Test
    @DisplayName("a hopper woken by its source pulls in that tick")
    void sourceWake() {
        final HopperFarm farm = new HopperFarm();
        farm.hopper(HOPPER, Direction.DOWN, true);
        farm.chest(ABOVE, 0, 27);
        farm.tick(true);
        assertEquals(HopperPark.PARKED_EMPTY, farm.parkState(HOPPER));

        final HopperParkMetrics.Snapshot before = HopperParkMetrics.snapshot();
        final Container chest = farm.containerAt(ABOVE);
        chest.setItem(0, new ItemStack(Items.COBBLESTONE, 8));
        chest.setChanged();
        farm.tick(true);

        assertEquals(
            1L,
            HopperFarm.since(before, HopperParkMetrics.snapshot()).wakes().getOrDefault(WakeReason.SOURCE, 0L),
            "the refilled chest is a source wake"
        );
        assertEquals(7, HopperFarm.items(farm.containerAt(ABOVE)), "the hopper pulled one item");
        assertEquals(1, HopperFarm.items(farm.hopperAt(HOPPER)), "the hopper took one item");
    }

    @Test
    @DisplayName("an item dropped into the hopper wakes it without waiting for the next tick")
    void itemWake() {
        final HopperFarm farm = new HopperFarm();
        farm.hopper(HOPPER, Direction.DOWN, true);
        farm.chest(ABOVE, 0, 27);
        farm.tick(true);
        assertEquals(HopperPark.PARKED_EMPTY, farm.parkState(HOPPER));

        final HopperParkMetrics.Snapshot before = HopperParkMetrics.snapshot();
        HopperPark.wake(farm.hopperAt(HOPPER));

        assertEquals(HopperPark.TICKING, farm.parkState(HOPPER), "the hopper runs vanilla in this tick");
        assertEquals(
            1L,
            HopperFarm.since(before, HopperParkMetrics.snapshot()).wakes().getOrDefault(WakeReason.ITEM_ENTERED, 0L),
            "the wake is the item one"
        );
    }

    @Test
    @DisplayName("a hopper never touches a container of another region")
    void foreignContainerIsRefused() {
        final HopperFarm farm = new HopperFarm();
        final BlockPos border = new BlockPos(15, 4, 1);
        final BlockPos foreign = new BlockPos(16, 4, 1);
        final HopperBlockEntity hopper = farm.hopper(border, Direction.EAST, true);
        farm.fill(hopper, 64);
        farm.chest(foreign, 0, 27);
        // chunk x 0 is ours, chunk x 1 is not
        farm.ownership((level, pos) -> pos.getX() >> 4 == 0);

        final HopperParkMetrics.Snapshot before = HopperParkMetrics.snapshot();
        final byte[] foreignBefore = farm.contents().get(foreign);
        for (int tick = 0; tick < 40; tick++) {
            farm.tick(true);
        }
        final HopperParkMetrics.Snapshot since = HopperFarm.since(before, HopperParkMetrics.snapshot());

        assertNull(HopperFarm.describe(foreignBefore, farm.contents().get(foreign)), "the foreign chest must not move");
        assertEquals(64 * 5, HopperFarm.items(hopper), "the hopper must not give anything away");
        assertTrue(since.foreignContainers() >= 40L, "every tick refuses the destination, got " + since.foreignContainers());
        assertEquals(HopperPark.TICKING, farm.parkState(border), "a border hopper stays on the vanilla path");
    }

    @Test
    @DisplayName("the same setup in its own region transfers normally")
    void ownedContainerIsRead() {
        final HopperFarm farm = new HopperFarm();
        final BlockPos hopperPos = new BlockPos(15, 4, 1);
        final BlockPos ownChunk = new BlockPos(14, 4, 1);
        final HopperBlockEntity hopper = farm.hopper(hopperPos, Direction.WEST, true);
        farm.fill(hopper, 64);
        farm.chest(ownChunk, 0, 27);
        farm.ownership((level, pos) -> pos.getX() >> 4 == 0);

        for (int tick = 0; tick < 20; tick++) {
            farm.tick(true);
        }

        assertEquals(3, HopperFarm.items(farm.containerAt(ownChunk)), "three pushes in twenty ticks");
        assertEquals(64 * 5 - 3, HopperFarm.items(hopper), "and three items given away");
    }

    private static HopperFarm pair(final int hopperItems, final int chestItems) {
        final HopperFarm farm = new HopperFarm();
        farm.fill(farm.hopper(HOPPER, Direction.DOWN, true), hopperItems);
        farm.chest(STORAGE, chestItems, 27);
        return farm;
    }
}
