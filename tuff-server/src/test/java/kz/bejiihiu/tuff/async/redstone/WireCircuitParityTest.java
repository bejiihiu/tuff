package kz.bejiihiu.tuff.async.redstone;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.ScheduledTickAccess;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The connection mask of a real wire over a fake world.
 *
 * <p>Two properties, both falsifiable without a server. First, one shape update is already a stable answer:
 * asking the wire to update the same side twice changes nothing, which is what lets the server apply a shape
 * as soon as a neighbour moves. Second, the mask is a function of the surroundings and not of the power on the
 * wire, so a wire that is switching cannot change its own shape by switching - the property that makes a
 * structure-only key even conceivable, and the one that has to be checked before any cache could be trusted.
 *
 * <p>The world is {@link WireWorld}: a {@code HashMap} behind the eight methods of a {@code BlockGetter}, with
 * the states under test being the real {@code Blocks.REDSTONE_WIRE} and the real repeater, observer, piston and
 * stone states. One of the layouts puts the wire run across the x=16 chunk border.
 */
@AllFeatures
@DisplayName("wire shape over a fake block getter")
class WireCircuitParityTest {

    private static final long SEED = 20261130L;

    @Test
    @DisplayName("the fake getter serves real wire states")
    void fakeGetterServesRealWireStates() {
        final WireWorld world = new WireWorld(null);
        assertInstanceOf(BlockGetter.class, world);
        final BlockPos pos = new BlockPos(0, 70, 0);
        world.put(pos, Blocks.REDSTONE_WIRE.defaultBlockState());
        assertTrue(world.getBlockState(pos).is(Blocks.REDSTONE_WIRE));
        assertTrue(world.getBlockState(pos.above()).isAir());
    }

    @Test
    @DisplayName("one shape update is already stable, for every wire of every circuit")
    void shapeUpdateIsStable() {
        final RandomSource random = RandomSource.create(SEED);
        for (WireCircuit.Kind kind : WireCircuit.Kind.values()) {
            final WireWorld world = new WireWorld(null);
            final WireCircuit circuit = WireCircuit.build(kind);
            circuit.install(world);
            final LevelReader reader = circuit.reader(world);
            final ScheduledTickAccess ticks = world.ticks();
            for (BlockPos pos : circuit.wires()) {
                final BlockState state = world.read(pos);
                for (Direction direction : Direction.Plane.HORIZONTAL) {
                    final BlockPos neighbourPos = pos.relative(direction);
                    final BlockState neighbour = world.read(neighbourPos);
                    final BlockState once = state.updateShape(reader, ticks, pos, direction, neighbourPos, neighbour, random);
                    final BlockState twice = once.updateShape(reader, ticks, pos, direction, neighbourPos, neighbour, random);
                    assertEquals(once, twice, kind + " " + pos.toShortString() + " " + direction + " is not stable");
                }
            }
        }
    }

    @Test
    @DisplayName("the shape does not depend on the power on the wire")
    void shapeIgnoresPower() {
        final RandomSource random = RandomSource.create(SEED);
        for (WireCircuit.Kind kind : WireCircuit.Kind.values()) {
            final WireWorld world = new WireWorld(null);
            final WireCircuit circuit = WireCircuit.build(kind);
            circuit.install(world);
            final LevelReader reader = circuit.reader(world);
            final ScheduledTickAccess ticks = world.ticks();
            for (BlockPos pos : circuit.wires()) {
                final BlockState state = world.read(pos);
                final BlockState dark = withPower(state, 0);
                final BlockState lit = withPower(state, 15);
                final BlockState darkMask = dark.updateShape(reader, ticks, pos, Direction.UP, pos.above(), world.read(pos.above()), random);
                final BlockState litMask = lit.updateShape(reader, ticks, pos, Direction.UP, pos.above(), world.read(pos.above()), random);
                assertEquals(sides(darkMask), sides(litMask), kind + " " + pos.toShortString() + " changed shape with power");
                assertTrue(litMask.is(Blocks.REDSTONE_WIRE));
            }
        }
    }

    @Test
    @DisplayName("the circuits really connect wires and one of them crosses a chunk border")
    void circuitsAreNotTrivial() {
        final WireWorld world = new WireWorld(null);
        final WireCircuit ladder = WireCircuit.build(WireCircuit.Kind.LADDER);
        ladder.install(world);
        final BlockState middle = world.read(new BlockPos(7, 0, 0));
        final BlockState mask = middle.updateShape(ladder.reader(world), world.ticks(), new BlockPos(7, 0, 0), Direction.UP, new BlockPos(7, 1, 0), world.read(new BlockPos(7, 1, 0)), RandomSource.create(SEED));
        assertNotEquals(sides(middle), sides(mask), "a wire in a ladder must connect to its neighbours");

        final WireCircuit boundary = WireCircuit.build(WireCircuit.Kind.BOUNDARY);
        assertTrue(boundary.wires().contains(new BlockPos(15, 0, 0)), "the run reaches the last block of chunk 0");
        assertTrue(boundary.wires().contains(new BlockPos(16, 0, 0)), "and continues into chunk 1");
    }

    private static BlockState withPower(final BlockState state, final int power) {
        return state.setValue(RedstoneWireBlock.POWER, power);
    }

    private static String sides(final BlockState state) {
        final StringBuilder out = new StringBuilder(8);
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            out.append(direction.name().charAt(0)).append('=').append(state.getValue(RedstoneWireBlock.PROPERTY_BY_DIRECTION.get(direction))).append(';');
        }
        return out.toString();
    }
}
