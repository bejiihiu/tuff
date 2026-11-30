package kz.bejiihiu.tuff.async.blockentity;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.util.Map;
import net.minecraft.core.BlockPos;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The gate of the park: a whole farm, ticked twice, once on the vanilla body and once behind the park,
 * compared after every tick.
 *
 * <p>What is compared each tick: the serialized slots of every container, the cooldown class of every
 * hopper, the positions whose contents changed (the {@code Level.blockEntityChanged} stream, which is
 * what a comparator and a neighbouring region would see) and the comparator notifications. Anything a
 * player, a comparator or another hopper could notice is in there, so a park that skips something it
 * cannot prove costs a red gate on the first tick it does.
 *
 * <p>The farm carries the shapes that matter: a chain of hoppers under a chest that runs dry (so hoppers
 * park empty and wake when the chest is refilled), a full hopper over a full chest and a full hopper over
 * a full furnace (park full), a hopper pushing sideways into a hopper that went to sleep (the
 * {@code tickedGameTime} trap), a hopper whose destination is in the next chunk, and a hopper over air,
 * which must never park.
 */
@AllFeatures
@DisplayName("hopper park parity")
class HopperParkParityTest {

    private static final int TICKS = 400;

    @AfterEach
    void restoreOwnership() {
        HopperPark.ownership = TickThread::isTickThreadFor;
    }

    @Test
    @DisplayName("every tick of a parked farm ends where the vanilla farm ends")
    void farmParity() {
        final HopperFarm reference = HopperFarm.scenario();
        final HopperFarm parked = HopperFarm.scenario();
        final int itemsBefore = total(reference);
        final int itemsBeforeParked = total(parked);
        final HopperParkMetrics.Snapshot before = HopperParkMetrics.snapshot();

        int bytes = 0;
        int lateReference = -1;
        int lateParked = -1;
        int earlyReference = -1;
        int earlyParked = -1;

        for (int tick = 1; tick <= TICKS; tick++) {
            reference.tick(false);
            parked.tick(true);

            final Map<BlockPos, byte[]> expected = reference.contents();
            final Map<BlockPos, byte[]> actual = parked.contents();
            final String difference = HopperFarm.describe(expected, actual);
            assertNull(difference, "tick " + tick + ", inventories: " + difference);
            for (final byte[] payload : expected.values()) {
                bytes += payload.length;
            }
            assertEquals(reference.cooldownClasses(), parked.cooldownClasses(), "tick " + tick + ", hopper cooldowns");
            assertEquals(reference.steps(), parked.steps(), "tick " + tick + ", hopper cooldowns after every ticker step");
            assertEquals(reference.changes(), parked.changes(), "tick " + tick + ", changed block entities");
            assertEquals(reference.signals(), parked.signals(), "tick " + tick + ", comparator notifications");

            if (lateReference < 0) {
                lateReference = pushCooldown(reference, HopperFarm.PUSHER, HopperFarm.RECEIVER);
                lateParked = pushCooldown(parked, HopperFarm.PUSHER, HopperFarm.RECEIVER);
            }
            if (earlyReference < 0) {
                earlyReference = pushCooldown(reference, HopperFarm.PUSHER_EARLY, HopperFarm.RECEIVER_EARLY);
                earlyParked = pushCooldown(parked, HopperFarm.PUSHER_EARLY, HopperFarm.RECEIVER_EARLY);
            }
        }

        final HopperParkMetrics.Snapshot since = HopperFarm.since(before, HopperParkMetrics.snapshot());
        System.out.println(HopperFarm.parityLine(TICKS, bytes, itemsBefore, since));

        // the trap, both ticker orders: a push into a sleeping hopper gives it the head start vanilla gives
        // it. The receiver ticking first means it already ticked this game tick (7), the pusher ticking
        // first means it has not (8) - and a frozen tickedGameTime would answer 7 both times.
        assertEquals(7, lateReference, "the receiver that ticked first gets seven in the vanilla run");
        assertEquals(7, lateParked, "the receiver that ticked first gets seven in the parked run");
        assertEquals(8, earlyReference, "the receiver whose turn is still ahead gets eight in the vanilla run");
        assertEquals(8, earlyParked, "the receiver whose turn is still ahead gets eight in the parked run");

        // the park was actually used, on both branches, and never threw
        assertTrue(since.parks() > 0L, "the farm must park something");
        assertTrue(since.parkedFullTicks() > 0L, "the full pair must sleep");
        assertTrue(since.parkedEmptyTicks() > 0L, "the dry chain must sleep");
        assertEquals(0L, since.failures(), "the hook must not throw");
        assertEquals(0L, since.refused(), "one chunk, nothing to refuse");

        // nothing was created or lost, and the hopper over air never went to sleep
        assertEquals(itemsBefore, total(reference), "items in the vanilla run");
        assertEquals(itemsBeforeParked, total(parked), "items in the parked run");
        assertEquals(itemsBefore, itemsBeforeParked, "both runs start with the same farm");
        assertEquals(HopperPark.TICKING, parked.parkState(HopperFarm.OPEN_HOPPER), "the hopper over air keeps ticking");
    }

    @Test
    @DisplayName("the vanilla body never parks, so the reference run is the unpatched path")
    void referenceDoesNotPark() {
        final HopperFarm farm = HopperFarm.scenario();
        final HopperParkMetrics.Snapshot before = HopperParkMetrics.snapshot();
        for (int tick = 0; tick < 20; tick++) {
            farm.tick(false);
        }
        final HopperParkMetrics.Snapshot since = HopperFarm.since(before, HopperParkMetrics.snapshot());
        assertEquals(0L, since.parks(), "the vanilla body has no park");
        assertEquals(0L, since.parkedFullTicks() + since.parkedEmptyTicks(), "the vanilla body skips nothing");
        for (final BlockPos pos : new BlockPos[] {HopperFarm.FULL_HOPPER, HopperFarm.LOWER, HopperFarm.RECEIVER}) {
            assertEquals(HopperPark.TICKING, farm.parkState(pos), pos + " must be ticking");
        }
    }

    /**
     * Returns the cooldown a receiver was given in the step of one pusher, or {@code -1} when that push
     * did not happen in the last tick.
     *
     * @param farm     farm to read
     * @param pusher   the hopper that pushed
     * @param receiver the hopper that received
     * @return the receiver's cooldown class right after the pusher's step
     */
    private static int pushCooldown(final HopperFarm farm, final BlockPos pusher, final BlockPos receiver) {
        for (final HopperFarm.Step step : farm.steps()) {
            if (!step.ticked().equals(pusher)) {
                continue;
            }
            final int cooldown = step.cooldowns().getOrDefault(receiver, 0);
            if (cooldown > 0) {
                return cooldown;
            }
        }
        return -1;
    }

    private static int total(final HopperFarm farm) {
        int items = 0;
        for (final BlockPos pos : new BlockPos[] {
            HopperFarm.SOURCE_CHEST, HopperFarm.UPPER, HopperFarm.MIDDLE, HopperFarm.LOWER,
            HopperFarm.SINK_CHEST, HopperFarm.SINK_CHEST_FAR, HopperFarm.FULL_HOPPER, HopperFarm.FULL_CHEST,
            HopperFarm.DOUBLE_HOPPER, HopperFarm.DOUBLE_CHEST, HopperFarm.DOUBLE_CHEST_FAR,
            HopperFarm.FURNACE_HOPPER, HopperFarm.FURNACE, HopperFarm.PUSHER, HopperFarm.RECEIVER,
            HopperFarm.RECEIVER_SOURCE, HopperFarm.PUSHER_EARLY, HopperFarm.RECEIVER_EARLY,
            HopperFarm.RECEIVER_EARLY_SOURCE, HopperFarm.OPEN_HOPPER, HopperFarm.EDGE_HOPPER, HopperFarm.EDGE_CHEST
        }) {
            items += HopperFarm.items(farm.containerAt(pos));
        }
        return items;
    }
}
