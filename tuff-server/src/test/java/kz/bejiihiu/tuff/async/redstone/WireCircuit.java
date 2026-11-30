package kz.bejiihiu.tuff.async.redstone;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.redstone.DefaultRedstoneWireEvaluator;
import org.jspecify.annotations.Nullable;

/**
 * One small circuit built out of real block states, and the two passes a tick runs over it.
 *
 * <p>The four layouts are the shapes a player builds: a fifteen-block wire ladder, a ring clock, a piston
 * door and a wire that crosses a chunk border. Devices are real too - repeaters with their real facing,
 * observers, pistons, stone floors - so the connection mask reads them exactly like the server would.
 *
 * <p>A tick does what an update storm does, only in a fixed order: recompute the shape of every wire, then
 * push power along the chain until neither pass changes anything (capped, because a ring would otherwise
 * oscillate forever). That order is not vanilla's sub-tick order and does not pretend to be; the parity gate
 * runs the same order twice, once against the unpatched read path and once with the memo, and compares the
 * full state of the circuit after every tick. The point is that the memo cannot change what the wire rule
 * computes, not that this is the scheduler.
 *
 * <p>{@link TestEvaluator} injects the block signal of a lever: everything else in
 * {@code calculateTargetStrength} is vanilla, including the incoming-wire rule that reads neighbouring states.
 */
final class WireCircuit {

    /**
     * The layouts the gate uses.
     */
    enum Kind {
        /** A fifteen-block wire ladder, the longest distance a wire signal can travel. */
        LADDER,
        /** A wire ring, which is the clock shape and the shape that makes a naive batch loop forever. */
        RING,
        /** Wires driving a piston, with an observer and a repeater in the connection path. */
        DOOR,
        /** A wire run that starts at x=10 and ends at x=21, so it crosses the x=16 chunk border. */
        BOUNDARY
    }

    private static final int MAX_POWER_PASSES = 16;

    private final List<BlockPos> wires = new ArrayList<>();
    private final List<BlockPos> knobs = new ArrayList<>();
    private final Map<BlockPos, BlockState[]> variants = new HashMap<>();
    private final Map<BlockPos, Integer> variantIndex = new HashMap<>();
    private final Map<BlockPos, BlockState> initial = new HashMap<>();
    private final List<BlockPos> inputs = new ArrayList<>();
    private final Map<BlockPos, Integer> blockSignal = new HashMap<>();
    private final Set<BlockPos> all = new HashSet<>();

    private WireCircuit() {
    }

    /**
     * Builds one copy of a layout.
     *
     * @param  kind layout to build
     * @return      a fresh circuit with its states, knobs and inputs
     */
    static WireCircuit build(final Kind kind) {
        final WireCircuit circuit = new WireCircuit();
        switch (kind) {
            case LADDER -> circuit.ladder();
            case RING -> circuit.ring();
            case DOOR -> circuit.door();
            case BOUNDARY -> circuit.boundary();
        }
        circuit.wires.sort(Comparator.naturalOrder());
        return circuit;
    }

    /**
     * Runs one circuit twice and returns the state of the circuit after every tick.
     *
     * @param  kind  layout to run
     * @param  seed  seed of the mutation sequence, shared by both runs
     * @param  ticks number of ticks to run
     * @param  memo  whether the run uses the patched read path
     * @return       the per-tick fingerprints, the highest total power seen and the chunk reads the run made
     */
    static Run run(final Kind kind, final long seed, final int ticks, final boolean memo) {
        final WireCircuit circuit = build(kind);
        final @Nullable RedstoneRegionState region = memo ? new RedstoneRegionState() : null;
        final WireWorld world = new WireWorld(region);
        circuit.install(world);
        final TestEvaluator evaluator = new TestEvaluator((RedstoneWireBlock) Blocks.REDSTONE_WIRE, circuit.blockSignal);
        final RandomSource random = RandomSource.create(seed);
        final List<String> timeline = new ArrayList<>(ticks);
        int maxPower = 0;
        for (int tick = 0; tick < ticks; tick++) {
            circuit.mutate(random, world);
            if (region != null) {
                region.beginCascade();
            }
            try {
                circuit.step(world, evaluator, random);
            } finally {
                if (region != null) {
                    region.endCascade();
                }
            }
            timeline.add(circuit.fingerprint(world));
            maxPower = Math.max(maxPower, circuit.totalPower(world));
        }
        return new Run(List.copyOf(timeline), maxPower, world.chunkReads());
    }

    /**
     * One run of a circuit.
     *
     * @param timeline   the circuit state after every tick
     * @param maxPower   the highest total wire power any tick reached
     * @param chunkReads reads that had to go to the block map
     */
    record Run(List<String> timeline, int maxPower, long chunkReads) {
    }

    private void ladder() {
        for (int x = 0; x <= 14; x++) {
            this.wire(x, 0, 0);
            this.floor(x, 0);
        }
        this.input(0, 0, 0, 15);
        this.toggle(new BlockPos(5, -1, 0), Blocks.STONE.defaultBlockState(), Blocks.AIR.defaultBlockState());
        this.toggle(new BlockPos(7, 1, 0), Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState());
        this.toggle(new BlockPos(11, 1, 0), Blocks.AIR.defaultBlockState(), Blocks.OAK_TRAPDOOR.defaultBlockState());
    }

    private void ring() {
        final int[][] cells = {{0, 0}, {1, 0}, {2, 0}, {2, 1}, {2, 2}, {1, 2}, {0, 2}, {0, 1}};
        for (int[] cell : cells) {
            this.wire(cell[0], 0, cell[1]);
        }
        for (int x = -1; x <= 3; x++) {
            for (int z = -1; z <= 3; z++) {
                this.floor(x, z);
            }
        }
        this.input(0, 0, 0, 15);
        this.toggle(new BlockPos(1, -1, 1), Blocks.STONE.defaultBlockState(), Blocks.AIR.defaultBlockState());
    }

    private void door() {
        for (int x = 0; x <= 5; x++) {
            this.wire(x, 0, 0);
        }
        for (int x = -1; x <= 7; x++) {
            for (int z = -1; z <= 1; z++) {
                this.floor(x, z);
            }
        }
        this.put(new BlockPos(6, 0, 0), Blocks.PISTON.defaultBlockState().setValue(BlockStateProperties.FACING, Direction.WEST));
        this.put(new BlockPos(3, 0, 1), Blocks.OBSERVER.defaultBlockState().setValue(BlockStateProperties.FACING, Direction.NORTH));
        this.input(0, 0, 0, 15);
        this.toggle(new BlockPos(6, 0, 0), Blocks.PISTON.defaultBlockState().setValue(BlockStateProperties.FACING, Direction.WEST),
            Blocks.PISTON.defaultBlockState().setValue(BlockStateProperties.FACING, Direction.EAST));
        this.toggle(new BlockPos(4, 0, -1), Blocks.REPEATER.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.SOUTH),
            Blocks.REPEATER.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH));
    }

    private void boundary() {
        for (int x = 10; x <= 21; x++) {
            this.wire(x, 0, 0);
            this.floor(x, 0);
        }
        this.put(new BlockPos(16, 0, 1), Blocks.REPEATER.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.WEST));
        this.put(new BlockPos(20, 1, 0), Blocks.OBSERVER.defaultBlockState().setValue(BlockStateProperties.FACING, Direction.DOWN));
        this.input(10, 0, 0, 15);
        this.input(21, 0, 0, 0);
        this.toggle(new BlockPos(16, 0, 1), Blocks.REPEATER.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.WEST),
            Blocks.REPEATER.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.EAST));
        this.toggle(new BlockPos(15, -1, 0), Blocks.STONE.defaultBlockState(), Blocks.AIR.defaultBlockState());
    }

    private void wire(final int x, final int y, final int z) {
        final BlockPos pos = new BlockPos(x, y, z);
        this.put(pos, Blocks.REDSTONE_WIRE.defaultBlockState());
        this.wires.add(pos);
    }

    private void floor(final int x, final int z) {
        this.put(new BlockPos(x, -1, z), Blocks.STONE.defaultBlockState());
    }

    private void input(final int x, final int y, final int z, final int power) {
        final BlockPos pos = new BlockPos(x, y, z);
        this.inputs.add(pos);
        this.blockSignal.put(pos, power);
        this.all.add(pos);
    }

    private void toggle(final BlockPos pos, final BlockState first, final BlockState second) {
        this.variants.put(pos, new BlockState[] {first, second});
        this.variantIndex.put(pos, 0);
        this.knobs.add(pos);
        this.all.add(pos);
    }

    private void put(final BlockPos pos, final BlockState state) {
        this.initial.put(pos, state);
        this.all.add(pos);
    }

    void install(final WireWorld world) {
        for (Map.Entry<BlockPos, BlockState> entry : this.initial.entrySet()) {
            world.put(entry.getKey(), entry.getValue());
        }
        for (Map.Entry<BlockPos, BlockState[]> entry : this.variants.entrySet()) {
            world.put(entry.getKey(), entry.getValue()[this.variantIndex.get(entry.getKey())]);
        }
    }

    private void mutate(final RandomSource random, final WireWorld world) {
        if (!this.knobs.isEmpty()) {
            final BlockPos knob = this.knobs.get(random.nextInt(this.knobs.size()));
            final int next = 1 - this.variantIndex.get(knob);
            this.variantIndex.put(knob, next);
            world.put(knob, this.variants.get(knob)[next]);
        }
        if (!this.inputs.isEmpty()) {
            final BlockPos input = this.inputs.get(random.nextInt(this.inputs.size()));
            this.blockSignal.put(input, random.nextInt(16));
        }
    }

    private void step(final WireWorld world, final TestEvaluator evaluator, final RandomSource random) {
        for (int pass = 0; pass < 2; pass++) {
            for (BlockPos pos : this.wires) {
                final BlockState state = world.read(pos);
                if (!state.is(Blocks.REDSTONE_WIRE)) {
                    continue;
                }
                final BlockState shaped = state.updateShape(world.level(), world.ticks(), pos, Direction.UP, pos.above(), world.read(pos.above()), random);
                if (shaped != state) {
                    world.write(pos, shaped);
                }
            }
        }
        for (int pass = 0; pass < MAX_POWER_PASSES; pass++) {
            boolean changed = false;
            for (BlockPos pos : this.wires) {
                final BlockState state = world.read(pos);
                if (!state.is(Blocks.REDSTONE_WIRE)) {
                    continue;
                }
                final int target = evaluator.calculateTargetStrength(world.level(), pos);
                if (target != state.getValue(RedstoneWireBlock.POWER)) {
                    world.write(pos, state.setValue(RedstoneWireBlock.POWER, target));
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
        }
    }

    private String fingerprint(final WireWorld world) {
        final StringBuilder out = new StringBuilder(this.all.size() * 24);
        for (BlockPos pos : this.all.stream().sorted().toList()) {
            out.append(pos.toShortString()).append('=').append(world.stored(pos)).append(';');
        }
        return out.toString();
    }

    private int totalPower(final WireWorld world) {
        int power = 0;
        for (BlockPos pos : this.wires) {
            final BlockState state = world.stored(pos);
            if (state.is(Blocks.REDSTONE_WIRE)) {
                power += state.getValue(RedstoneWireBlock.POWER);
            }
        }
        return power;
    }

    List<BlockPos> wires() {
        return List.copyOf(this.wires);
    }

    LevelReader reader(final WireWorld world) {
        return world.level();
    }

    /**
     * The vanilla evaluator with the block signal of a lever handed in instead of read.
     */
    static final class TestEvaluator extends DefaultRedstoneWireEvaluator {

        private final Map<BlockPos, Integer> blockSignal;

        TestEvaluator(final RedstoneWireBlock wire, final Map<BlockPos, Integer> blockSignal) {
            super(wire);
            this.blockSignal = blockSignal;
        }

        @Override
        protected int getBlockSignal(final Level level, final BlockPos pos) {
            return this.blockSignal.getOrDefault(pos, 0);
        }
    }
}
