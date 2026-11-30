package kz.bejiihiu.tuff.bars;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The toggle rules: one bar per player, turning on a second one replaces the first, and a choice a player
 * never made is nothing shown.
 */
class BarPreferencesTest {

    private final UUID alice = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private final UUID bob = UUID.fromString("00000000-0000-0000-0000-000000000002");

    @Test
    void toggleTurnsABarOnAndOffAgain() {
        final BarPreferences state = new BarPreferences(Map.of());

        assertTrue(state.toggle(this.alice, BarId.RAM));
        assertEquals(BarId.RAM, state.active(this.alice));

        assertFalse(state.toggle(this.alice, BarId.RAM));
        assertNull(state.active(this.alice));
    }

    @Test
    void enablingAnotherBarReplacesTheFirst() {
        final BarPreferences state = new BarPreferences(Map.of());
        state.enable(this.alice, BarId.RAM);

        assertTrue(state.enable(this.alice, BarId.TPS), "a different bar is a change");
        assertEquals(BarId.TPS, state.active(this.alice), "one bar per player");
        assertEquals(1, state.snapshot().size(), "the replaced choice is gone, not stacked");
    }

    @Test
    void disableOnlyClearsTheBarThePlayerActuallyHas() {
        final BarPreferences state = new BarPreferences(Map.of());
        state.enable(this.alice, BarId.RAM);

        assertFalse(state.disable(this.alice, BarId.TPS), "another bar is not the active one");
        assertEquals(BarId.RAM, state.active(this.alice));

        assertTrue(state.disable(this.alice, BarId.RAM));
        assertNull(state.active(this.alice));
        assertTrue(state.snapshot().isEmpty(), "no empty entry is kept around");
    }

    @Test
    void enablingTheActiveBarReportsNoChange() {
        final BarPreferences state = new BarPreferences(Map.of());
        state.enable(this.alice, BarId.RAM);

        assertFalse(state.enable(this.alice, BarId.RAM));
        assertEquals(BarId.RAM, state.active(this.alice));
    }

    @Test
    void playersAreIndependent() {
        final BarPreferences state = new BarPreferences(Map.of());

        state.enable(this.alice, BarId.WORLD);
        state.enable(this.bob, BarId.PLAYERS);

        assertEquals(BarId.WORLD, state.active(this.alice));
        assertEquals(BarId.PLAYERS, state.active(this.bob));
        assertEquals(2, state.snapshot().size());
    }

    @Test
    void aStoredChoiceIsTheStateAfterARejoin() {
        final BarPreferences before = new BarPreferences(Map.of());
        before.enable(this.alice, BarId.MSPT);

        // the store is what a rejoin reads; the constructor is the same door
        final BarPreferences after = new BarPreferences(before.snapshot());

        assertEquals(BarId.MSPT, after.active(this.alice));
        assertNotNull(after.active(this.alice));
    }

    @Test
    void clearDropsTheChoiceOfOnePlayer() {
        final BarPreferences state = new BarPreferences(Map.of());
        state.enable(this.alice, BarId.RAM);
        state.enable(this.bob, BarId.TPS);

        state.clear(this.alice);

        assertNull(state.active(this.alice));
        assertEquals(BarId.TPS, state.active(this.bob), "clearing one player leaves the other one alone");
    }

    @Test
    void snapshotIsACopy() {
        final BarPreferences state = new BarPreferences(Map.of());
        state.enable(this.alice, BarId.RAM);

        final Map<UUID, BarId> snapshot = state.snapshot();
        state.enable(this.alice, BarId.TPS);

        assertEquals(BarId.RAM, snapshot.get(this.alice), "a snapshot taken earlier does not move");
    }
}
