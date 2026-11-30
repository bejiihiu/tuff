package kz.bejiihiu.tuff.async.redstone;

import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.NeighborUpdater;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.block.CraftBlock;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.plugin.PluginManager;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code BlockPhysicsEvent} guard, both halves.
 *
 * <p>Quiet half: with no listener the event, its two {@code CraftBlock} wrappers and the cloned
 * {@code BlockData} are not built - the construction counter stays at zero and the level is never asked for
 * its server - while the neighbour update itself still runs.
 *
 * <p>Listener half: the same call builds exactly one event, and its arguments are the values the unconditional
 * construction used: the updated position, the state's material and the source position. A cancelled event
 * still stops the update, which is the whole reason the event exists.
 *
 * <p>{@code hasPhysicsEvent} is a public field on the region data, so the test sets it on a mock the same way
 * the tick does. The value is read once per region tick, which is why a listener registered in the middle of a
 * tick sees events from the next one - the sibling path at {@code Level.setBlock} already has that window.
 */
@AllFeatures
@DisplayName("redstone physics event guard")
class RedstonePhysicsGateTest {

    private static final BlockPos POS = new BlockPos(3, 4, 5);
    private static final BlockPos SOURCE = POS.west();

    @Test
    @DisplayName("no listener builds no event and still updates the neighbour")
    void quietPathBuildsNothing() throws ReflectiveOperationException {
        final Level level = Mockito.mock(Level.class);
        final RegionizedWorldData data = region(false);
        Mockito.when(level.getCurrentWorldData()).thenReturn(data);
        final BlockState state = Mockito.spy(Blocks.STONE.defaultBlockState());
        final RedstoneMetrics.Snapshot before = RedstoneMetrics.snapshot();

        try (MockedConstruction<BlockPhysicsEvent> constructed = Mockito.mockConstruction(BlockPhysicsEvent.class)) {
            NeighborUpdater.executeUpdate(level, state, POS, Blocks.LEVER, null, false, SOURCE);

            assertEquals(0, constructed.constructed().size(), "nobody listens, so the event object must not exist");
        }

        Mockito.verify(state).handleNeighborChanged(level, POS, Blocks.LEVER, null, false);
        Mockito.verify(level, Mockito.never()).getCraftServer();
        assertEquals(1L, delta(before).physicsEventsSkipped(), "the skip is counted");
    }

    @Test
    @DisplayName("a listener sees one event with the same values")
    void listenerSeesTheSameEvent() throws ReflectiveOperationException {
        final Level level = Mockito.mock(Level.class);
        final CraftServer server = Mockito.mock(CraftServer.class);
        final PluginManager plugins = Mockito.mock(PluginManager.class);
        Mockito.when(level.getCurrentWorldData()).thenReturn(region(true));
        Mockito.when(level.getCraftServer()).thenReturn(server);
        Mockito.when(server.getPluginManager()).thenReturn(plugins);
        final BlockState state = Mockito.spy(Blocks.STONE.defaultBlockState());
        final RedstoneMetrics.Snapshot before = RedstoneMetrics.snapshot();
        final List<List<?>> arguments = new ArrayList<>();

        try (MockedConstruction<BlockPhysicsEvent> constructed = Mockito.mockConstruction(BlockPhysicsEvent.class,
            (event, context) -> arguments.add(context.arguments()))) {
            NeighborUpdater.executeUpdate(level, state, POS, Blocks.LEVER, null, false, SOURCE);

            assertEquals(1, constructed.constructed().size(), "a listener exists, so exactly one event is built");
            final List<?> eventArguments = arguments.get(0);
            final CraftBlock block = (CraftBlock) eventArguments.get(0);
            final BlockData changed = (BlockData) eventArguments.get(1);
            final CraftBlock source = (CraftBlock) eventArguments.get(2);
            assertEquals(POS, block.getPosition(), "the event carries the updated position");
            assertEquals(Material.STONE, changed.getMaterial(), "the event carries the state's material");
            assertEquals(SOURCE, source.getPosition(), "the event carries the source position");
            assertSame(level, block.getLevel(), "the block wrapper points at the same level");
        }

        Mockito.verify(plugins).callEvent(Mockito.any(BlockPhysicsEvent.class));
        Mockito.verify(state).handleNeighborChanged(level, POS, Blocks.LEVER, null, false);
        assertEquals(0L, delta(before).physicsEventsSkipped(), "nothing was skipped");
    }

    @Test
    @DisplayName("ten thousand updates build nothing quiet and ten thousand events loud")
    void allocationCounts() throws ReflectiveOperationException {
        final Level level = Mockito.mock(Level.class);
        final CraftServer server = Mockito.mock(CraftServer.class);
        final PluginManager plugins = Mockito.mock(PluginManager.class);
        final RegionizedWorldData quiet = region(false);
        final RegionizedWorldData loud = region(true);
        Mockito.when(level.getCraftServer()).thenReturn(server);
        Mockito.when(server.getPluginManager()).thenReturn(plugins);
        final BlockState state = Mockito.spy(Blocks.STONE.defaultBlockState());

        try (MockedConstruction<BlockPhysicsEvent> constructed = Mockito.mockConstruction(BlockPhysicsEvent.class)) {
            Mockito.when(level.getCurrentWorldData()).thenReturn(quiet);
            for (int update = 0; update < 10_000; update++) {
                NeighborUpdater.executeUpdate(level, state, POS, Blocks.LEVER, null, false, SOURCE);
            }
            assertEquals(0, constructed.constructed().size(), "10,000 quiet updates build zero events");

            Mockito.when(level.getCurrentWorldData()).thenReturn(loud);
            for (int update = 0; update < 10_000; update++) {
                NeighborUpdater.executeUpdate(level, state, POS, Blocks.LEVER, null, false, SOURCE);
            }
            assertEquals(10_000, constructed.constructed().size(), "10,000 loud updates build one event each");
        }
    }

    @Test
    @DisplayName("a cancelled event still stops the neighbour update")
    void cancellationStillWorks() throws ReflectiveOperationException {
        final Level level = Mockito.mock(Level.class);
        final CraftServer server = Mockito.mock(CraftServer.class);
        final PluginManager plugins = Mockito.mock(PluginManager.class);
        Mockito.when(level.getCurrentWorldData()).thenReturn(region(true));
        Mockito.when(level.getCraftServer()).thenReturn(server);
        Mockito.when(server.getPluginManager()).thenReturn(plugins);
        final BlockState state = Mockito.spy(Blocks.STONE.defaultBlockState());

        try (MockedConstruction<BlockPhysicsEvent> constructed =
                 Mockito.mockConstruction(BlockPhysicsEvent.class, (event, context) -> Mockito.when(event.isCancelled()).thenReturn(true))) {
            NeighborUpdater.executeUpdate(level, state, POS, Blocks.LEVER, null, false, SOURCE);

            assertEquals(1, constructed.constructed().size());
        }

        Mockito.verify(state, Mockito.never()).handleNeighborChanged(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyBoolean());
    }

    @Test
    @DisplayName("the guard asks the region, and has no region it can only answer yes")
    void guardAnswers() throws ReflectiveOperationException {
        final Level level = Mockito.mock(Level.class);
        Mockito.when(level.getCurrentWorldData()).thenReturn(region(false));
        assertFalse(NeighborUpdater.shouldCallPhysicsEvent(level));

        final RegionizedWorldData listening = region(true);
        Mockito.when(level.getCurrentWorldData()).thenReturn(listening);
        assertTrue(NeighborUpdater.shouldCallPhysicsEvent(level));

        Mockito.when(level.getCurrentWorldData()).thenReturn(null);
        assertTrue(NeighborUpdater.shouldCallPhysicsEvent(level), "off-region keeps the old behaviour");
    }

    private static RegionizedWorldData region(final boolean hasPhysicsEvent) throws ReflectiveOperationException {
        final RegionizedWorldData data = Mockito.mock(RegionizedWorldData.class);
        final Field field = RegionizedWorldData.class.getField("hasPhysicsEvent");
        field.setBoolean(data, hasPhysicsEvent);
        return data;
    }

    private static RedstoneMetrics.Snapshot delta(final RedstoneMetrics.Snapshot before) {
        final RedstoneMetrics.Snapshot after = RedstoneMetrics.snapshot();
        return new RedstoneMetrics.Snapshot(
            after.cascades() - before.cascades(),
            after.updates() - before.updates(),
            after.crossRegionDrops() - before.crossRegionDrops(),
            after.unloadedDrops() - before.unloadedDrops(),
            after.physicsEventsSkipped() - before.physicsEventsSkipped(),
            after.memoHits() - before.memoHits(),
            after.memoMisses() - before.memoMisses()
        );
    }
}
