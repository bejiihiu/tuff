package kz.bejiihiu.tuff.async.blockentity;

import io.papermc.paper.configuration.WorldConfiguration;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import org.bukkit.support.RegistryHelper;
import org.jspecify.annotations.Nullable;
import org.mockito.Mockito;
import org.spigotmc.SpigotWorldConfig;

/**
 * A hopper farm on a mocked level, driven by vanilla's own tick body.
 *
 * <p>Everything that is not the world is real: the block entities are the vanilla classes, the stacks
 * are vanilla stacks, the cooldowns are the spigot numbers, and the tick is the tick
 * {@code Level.tickBlockEntities} would call, in the order a region would call it. The only double is
 * the level: it answers the reads a hopper makes of the world - block state, block entity, the ticking
 * region data, the redstone time and the two configs - and records every change notification, so the
 * stream a comparator would see can be compared as well as the inventories.
 *
 * <p>Two runs are possible on the same fixture: {@link #tick(boolean)} with {@code false} calls the
 * vanilla body, with {@code true} calls the body with the park in front of it.
 */
final class HopperFarm {

    // the chain: chest, three hoppers, a double chest
    static final BlockPos SOURCE_CHEST = new BlockPos(2, 7, 2);
    static final BlockPos UPPER = new BlockPos(2, 6, 2);
    static final BlockPos MIDDLE = new BlockPos(2, 5, 2);
    static final BlockPos LOWER = new BlockPos(2, 4, 2);
    static final BlockPos SINK_CHEST = new BlockPos(2, 3, 2);
    static final BlockPos SINK_CHEST_FAR = new BlockPos(3, 3, 2);

    // a full hopper over a full chest
    static final BlockPos FULL_HOPPER = new BlockPos(6, 5, 6);
    static final BlockPos FULL_CHEST = new BlockPos(6, 4, 6);

    // a full hopper over a full double chest
    static final BlockPos DOUBLE_HOPPER = new BlockPos(13, 5, 6);
    static final BlockPos DOUBLE_CHEST = new BlockPos(13, 4, 6);
    static final BlockPos DOUBLE_CHEST_FAR = new BlockPos(14, 4, 6);

    // a full hopper over a full furnace
    static final BlockPos FURNACE_HOPPER = new BlockPos(9, 5, 9);
    static final BlockPos FURNACE = new BlockPos(9, 4, 9);

    // a hopper pushing sideways into a hopper that went to sleep under an empty chest, receiver ticked first
    static final BlockPos PUSHER = new BlockPos(4, 4, 12);
    static final BlockPos RECEIVER = new BlockPos(5, 4, 12);
    static final BlockPos RECEIVER_SOURCE = new BlockPos(5, 5, 12);

    // the same pair the other way round: the pusher ticks first, so vanilla gives the receiver 8, not 7
    static final BlockPos PUSHER_EARLY = new BlockPos(7, 4, 12);
    static final BlockPos RECEIVER_EARLY = new BlockPos(6, 4, 12);
    static final BlockPos RECEIVER_EARLY_SOURCE = new BlockPos(6, 5, 12);

    // a hopper over air, which must keep ticking
    static final BlockPos OPEN_HOPPER = new BlockPos(12, 4, 12);

    // a hopper whose destination is in the next chunk: owned here, so it must transfer exactly like the rest
    static final BlockPos EDGE_HOPPER = new BlockPos(15, 4, 2);
    static final BlockPos EDGE_CHEST = new BlockPos(16, 4, 2);

    private static final BlockPos[] ORDER = {
        RECEIVER, LOWER, MIDDLE, UPPER, PUSHER, PUSHER_EARLY, RECEIVER_EARLY, FULL_HOPPER, DOUBLE_HOPPER,
        FURNACE_HOPPER, OPEN_HOPPER, EDGE_HOPPER
    };

    private final ServerLevel level = Mockito.mock(ServerLevel.class);
    private final RegionizedWorldData worldData = Mockito.mock(RegionizedWorldData.class);
    private final SpigotWorldConfig spigot = Mockito.mock(SpigotWorldConfig.class);
    private final Map<BlockPos, BlockState> states = new HashMap<>();
    private final Map<BlockPos, BlockEntity> blocks = new HashMap<>();
    private final List<BlockPos> tickers = new ArrayList<>();
    private final List<TickingBlockEntity> tickerEntities = new ArrayList<>();
    private final Set<Long> changed = new HashSet<>();
    private final Set<Long> before = new HashSet<>();
    private final Set<Long> watched = new HashSet<>();
    private final Map<Long, Long> epochs = new HashMap<>();
    private final AtomicReference<Object> clusterState = new AtomicReference<>();
    private final List<BlockPos> changes = new ArrayList<>();
    private final List<BlockPos> signals = new ArrayList<>();
    private final List<Step> steps = new ArrayList<>();
    private long redstoneTime;
    private int entityLookups;

    HopperFarm() {
        setField(this.spigot, "hopperTransfer", 8);
        setField(this.spigot, "hopperCheck", 1);
        setField(this.spigot, "hopperAmount", 1);
        setField(this.spigot, "hopperCanLoadChunks", false);
        setField(this.level, "spigotConfig", this.spigot);

        Mockito.when(this.level.isClientSide()).thenReturn(false);
        Mockito.when(this.level.getCurrentWorldData()).thenReturn(this.worldData);
        Mockito.when(this.level.paperConfig()).thenReturn(paperConfig());
        Mockito.when(this.level.getBlockState(Mockito.any())).thenAnswer(call -> this.stateAt(call.getArgument(0)));
        // the chest combiner asks this one, and a null means "that chunk is not loaded"
        Mockito.when(this.level.getBlockStateIfLoaded(Mockito.any())).thenAnswer(call -> this.states.get(call.getArgument(0)));
        Mockito.when(this.level.getBlockEntity(Mockito.any())).thenAnswer(call -> this.blocks.get(call.getArgument(0)));
        Mockito.when(this.level.hasChunkAt(Mockito.any())).thenReturn(true);
        Mockito.when(this.level.shouldTickBlocksAt(Mockito.any(BlockPos.class))).thenReturn(true);
        Mockito.when(this.level.getRedstoneGameTime()).thenAnswer(call -> this.redstoneTime);
        Mockito.when(this.level.getEntitiesOfClass(Mockito.<Class<Entity>>any(), Mockito.any(), Mockito.any()))
            .thenAnswer(call -> {
                this.entityLookups++;
                return List.of();
            });

        Mockito.when(this.worldData.tuff$changedBlockEntity(Mockito.anyLong()))
            .thenAnswer(call -> this.changed.contains(call.getArgument(0, Long.class))
                || this.before.contains(call.getArgument(0, Long.class)));
        Mockito.doAnswer(call -> {
            final long position = call.getArgument(0, Long.class);
            this.changed.add(position);
            if (this.watched.contains(position)) {
                this.epochs.merge(position, 1L, Long::sum);
            }
            return null;
        }).when(this.worldData).tuff$noteBlockEntityChange(Mockito.anyLong());
        Mockito.doAnswer(call -> {
            // the patch keeps one tick of history, so a hopper that already had its turn still wakes
            this.before.clear();
            this.before.addAll(this.changed);
            this.changed.clear();
            return null;
        }).when(this.worldData).tuff$rotateBlockEntityChanges();
        Mockito.when(this.worldData.tuff$blockEntityEpoch(Mockito.anyLong()))
            .thenAnswer(call -> this.epochs.getOrDefault(call.getArgument(0, Long.class), 0L));
        Mockito.doAnswer(call -> {
            this.watched.add(call.getArgument(0, Long.class));
            return null;
        }).when(this.worldData).tuff$watchBlockEntity(Mockito.anyLong());
        Mockito.doAnswer(call -> {
            this.watched.clear();
            this.epochs.clear();
            return null;
        }).when(this.worldData).tuff$clearWatchedBlockEntities();
        Mockito.when(this.worldData.getBlockEntityTickers()).thenAnswer(call -> this.tickerEntities);
        Mockito.when(this.worldData.tuff$blockEntityClusters()).thenAnswer(call -> this.clusterState.get());
        Mockito.doAnswer(call -> {
            this.clusterState.set(call.getArgument(0));
            return null;
        }).when(this.worldData).tuff$blockEntityClusters(Mockito.any());

        // what the patched Level.blockEntityChanged does, plus the record the parity gate compares
        Mockito.doAnswer(call -> {
            final BlockPos pos = call.getArgument(0);
            this.changes.add(pos);
            HopperPark.noteChange(this.level, pos);
            return null;
        }).when(this.level).blockEntityChanged(Mockito.any());
        Mockito.doAnswer(call -> {
            this.signals.add(call.getArgument(0));
            return null;
        }).when(this.level).updateNeighbourForOutputSignal(Mockito.any(), Mockito.any());

        // no plugin listens for the hopper move events, which is what the region data would say on a
        // stock server: the move goes straight to the slots instead of through a Bukkit event
        setField(this.worldData, "skipHopperEvents", true);

        // the live answer needs a tick thread, so the harness describes the region instead
        HopperPark.ownership = (checked, pos) -> true;
        BlockEntityClusters.ownership = permissiveOwnership();
        BlockEntityClusters.submitter = (task, done) -> {
            try {
                done.accept(task.execute());
            } catch (Exception _) {
                done.accept(null);
            }
        };
    }

    static BlockEntityClusters.Ownership permissiveOwnership() {
        return new BlockEntityClusters.Ownership() {

            @Override
            public boolean owns(final Level level, final BlockPos pos) {
                return true;
            }

            @Override
            public boolean ownsCube(final Level level, final BlockPos origin, final int radius) {
                return true;
            }
        };
    }

    /**
     * Builds the farm every gate runs: a chain whose sink is a double chest, a full pair, a full hopper
     * over a full double chest, a full furnace, two sideways pushes into a sleeping hopper (one with the
     * receiver ticking first, one with the pusher first), a hopper through a chunk border and one over air.
     *
     * @return the farm
     */
    static HopperFarm scenario() {
        final HopperFarm farm = new HopperFarm();
        farm.chest(SOURCE_CHEST, 3, 1);
        farm.hopper(UPPER, Direction.DOWN);
        farm.hopper(MIDDLE, Direction.DOWN);
        farm.hopper(LOWER, Direction.DOWN);
        farm.doubleChest(SINK_CHEST, SINK_CHEST_FAR, 0);
        farm.fill(farm.hopper(FULL_HOPPER, Direction.DOWN), 64);
        farm.chest(FULL_CHEST, 64, 27);
        farm.fill(farm.hopper(DOUBLE_HOPPER, Direction.DOWN), 64);
        farm.doubleChest(DOUBLE_CHEST, DOUBLE_CHEST_FAR, 64);
        farm.fill(farm.hopper(FURNACE_HOPPER, Direction.DOWN), 64);
        farm.furnace(FURNACE, 64, 64);
        farm.fill(farm.hopper(PUSHER, Direction.EAST), 64);
        farm.hopper(RECEIVER, Direction.DOWN);
        farm.chest(RECEIVER_SOURCE, 0, 1);
        farm.fill(farm.hopper(PUSHER_EARLY, Direction.WEST), 64);
        farm.hopper(RECEIVER_EARLY, Direction.DOWN);
        farm.chest(RECEIVER_EARLY_SOURCE, 0, 1);
        farm.hopper(OPEN_HOPPER, Direction.DOWN);
        farm.fill(farm.hopper(EDGE_HOPPER, Direction.EAST), 64);
        farm.chest(EDGE_CHEST, 0, 27);
        farm.order(ORDER);
        return farm;
    }

    /**
     * One ticker step: the hopper that ran, and the cooldown class of every hopper right after it.
     *
     * @param ticked    the hopper whose tick just finished
     * @param cooldowns cooldown class of every hopper of the farm at that moment
     */
    record Step(BlockPos ticked, Map<BlockPos, Integer> cooldowns) {
    }

    HopperBlockEntity hopper(final BlockPos pos, final Direction facing) {
        return this.hopper(pos, facing, true);
    }

    HopperBlockEntity hopper(final BlockPos pos, final Direction facing, final boolean enabled) {
        final BlockState state = Blocks.HOPPER.defaultBlockState()
            .setValue(HopperBlock.FACING, facing)
            .setValue(HopperBlock.ENABLED, enabled);
        final HopperBlockEntity hopper = new HopperBlockEntity(pos, state);
        this.place(hopper, state);
        this.tickers.add(pos);
        return hopper;
    }

    /**
     * Fills every slot of a hopper with one stack of cobblestone.
     *
     * @param hopper hopper to fill
     * @param count  items per slot
     */
    void fill(final HopperBlockEntity hopper, final int count) {
        for (int slot = 0; slot < hopper.getContainerSize(); slot++) {
            hopper.setItem(slot, new ItemStack(Items.COBBLESTONE, count));
        }
    }

    ChestBlockEntity chest(final BlockPos pos, final int count, final int slots) {
        final ChestBlockEntity chest = new ChestBlockEntity(pos, Blocks.CHEST.defaultBlockState());
        this.place(chest, Blocks.CHEST.defaultBlockState());
        for (int slot = 0; slot < slots; slot++) {
            chest.setItem(slot, count == 0 ? ItemStack.EMPTY : new ItemStack(Items.COBBLESTONE, count));
        }
        return chest;
    }

    /**
     * Builds a double chest - the first half connected east to the second - and fills both.
     *
     * @param first  the half at this position
     * @param second the other half, one block east
     * @param count  items per slot, in both halves
     * @return the first half
     */
    ChestBlockEntity doubleChest(final BlockPos first, final BlockPos second, final int count) {
        final BlockState nearState = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.TYPE, ChestType.LEFT);
        final BlockState farState = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.TYPE, ChestType.RIGHT);
        final ChestBlockEntity near = new ChestBlockEntity(first, nearState);
        this.place(near, nearState);
        final ChestBlockEntity far = new ChestBlockEntity(second, farState);
        this.place(far, farState);
        for (int slot = 0; slot < 27; slot++) {
            near.setItem(slot, count == 0 ? ItemStack.EMPTY : new ItemStack(Items.COBBLESTONE, count));
            far.setItem(slot, count == 0 ? ItemStack.EMPTY : new ItemStack(Items.COBBLESTONE, count));
        }
        return near;
    }

    FurnaceBlockEntity furnace(final BlockPos pos, final int input, final int fuel) {
        final FurnaceBlockEntity furnace = new FurnaceBlockEntity(pos, Blocks.FURNACE.defaultBlockState());
        // the slots go in before the level: filling the input asks the recipe manager, and there is no
        // server behind this level to own one
        furnace.setItem(0, input == 0 ? ItemStack.EMPTY : new ItemStack(Items.COBBLESTONE, input));
        furnace.setItem(1, fuel == 0 ? ItemStack.EMPTY : new ItemStack(Items.COAL, fuel));
        this.place(furnace, Blocks.FURNACE.defaultBlockState());
        return furnace;
    }

    /**
     * Puts the farm's hoppers in a ticker order.
     *
     * @param order positions, in the order the region would tick them
     */
    void order(final BlockPos... order) {
        this.tickers.clear();
        this.tickers.addAll(List.of(order));
        this.tickerEntities.clear();
        for (final BlockPos pos : order) {
            final BlockEntity block = this.blocks.get(pos);
            this.tickerEntities.add(new TickingBlockEntity() {

                @Override
                public void tick() {
                }

                @Override
                public boolean isRemoved() {
                    return block == null || block.isRemoved();
                }

                @Override
                public BlockPos getPos() {
                    return pos;
                }

                @Override
                public String getType() {
                    return "test";
                }

                @Override
                public BlockEntity getTileEntity() {
                    return block;
                }
            });
        }
    }

    /**
     * Replaces the block state of a position, the way a block update would.
     *
     * @param pos   position
     * @param state new state
     */
    void setState(final BlockPos pos, final BlockState state) {
        this.states.put(pos, state);
        // what the patched LevelChunk.setBlockState does
        HopperPark.noteChange(this.level, pos);
    }

    /**
     * Places a plain block with no block entity, such as the stone above a loop hopper.
     *
     * @param pos   position
     * @param state block state
     */
    void block(final BlockPos pos, final BlockState state) {
        this.states.put(pos, state);
    }

    /**
     * Removes a block entity, the way a chunk unload would.
     *
     * @param pos position
     */
    void removeBlock(final BlockPos pos) {
        this.blocks.remove(pos);
        this.states.remove(pos);
    }

    /**
     * Runs one tick of the farm.
     *
     * @param park {@code true} to run the hooked body, {@code false} for the vanilla body
     */
    void tick(final boolean park) {
        this.redstoneTime++;
        this.changes.clear();
        this.steps.clear();
        for (final BlockPos pos : this.tickers) {
            final BlockEntity block = this.blocks.get(pos);
            if (!(block instanceof HopperBlockEntity hopper) || hopper.isRemoved()) {
                continue;
            }
            final BlockState state = this.stateAt(pos);
            if (park) {
                HopperBlockEntity.pushItemsTick(this.level, pos, state, hopper);
            } else {
                HopperBlockEntity.pushItemsTickVanilla(this.level, pos, state, hopper);
            }
            this.steps.add(new Step(pos, this.cooldownClasses()));
        }
        // what the patched Level.tickBlockEntities does at the end of its loop
        HopperPark.endTick(this.worldData);
    }

    /**
     * Runs one tick with the cluster hook in front of the vanilla body, without the park. The cluster
     * gate wants the cluster layer on its own; the park gate keeps running the patched body.
     */
    void tickCluster() {
        this.redstoneTime++;
        this.changes.clear();
        this.steps.clear();
        for (final BlockPos pos : this.tickers) {
            final BlockEntity block = this.blocks.get(pos);
            if (!(block instanceof HopperBlockEntity hopper) || hopper.isRemoved()) {
                continue;
            }
            final BlockState state = this.stateAt(pos);
            if (!BlockEntityClusters.tick(this.level, pos, state, hopper)) {
                HopperBlockEntity.pushItemsTickVanilla(this.level, pos, state, hopper);
            }
            this.steps.add(new Step(pos, this.cooldownClasses()));
        }
        // what the patched Level.tickBlockEntities does at the end of its loop
        HopperPark.endTick(this.worldData);
    }

    /**
     * Returns what happened inside the last tick, one entry per hopper that ticked.
     *
     * <p>Cooldowns are compared after every ticker step and not only at the end of the tick: a pusher
     * that runs before its receiver sets a cooldown that the receiver then decrements in its own step, so
     * the end of the tick cannot tell 7 from 8. This can.
     *
     * @return the steps of the last tick, in ticker order
     */
    List<Step> steps() {
        return List.copyOf(this.steps);
    }

    /**
     * Serializes every container of the farm, one entry per position.
     *
     * @return the slots of every container, as NBT bytes, in position order
     */
    Map<BlockPos, byte[]> contents() {
        final Map<BlockPos, byte[]> out = new LinkedHashMap<>();
        this.blocks.entrySet().stream()
            .filter(entry -> entry.getValue() instanceof Container)
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> out.put(entry.getKey(), content((Container) entry.getValue())));
        return out;
    }

    /**
     * Reads the cooldown of every hopper as the only thing that matters about it: whether it is above
     * zero, how much time is left, and whether it is on a custom cooldown. A parked hopper stops
     * counting down and vanilla lets the value run negative, so the raw value is not comparable.
     *
     * @return the cooldown class of every hopper
     */
    Map<BlockPos, Integer> cooldownClasses() {
        final Map<BlockPos, Integer> out = new LinkedHashMap<>();
        this.blocks.entrySet().stream()
            .filter(entry -> entry.getValue() instanceof HopperBlockEntity)
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> {
                final int cooldown = ((HopperBlockEntity) entry.getValue()).cooldownTime;
                out.put(entry.getKey(), cooldown > 8 ? 9 : Math.max(cooldown, 0));
            });
        return out;
    }

    /**
     * Returns the positions the farm was told changed during the last tick, in order.
     *
     * @return the change notifications of one tick
     */
    List<BlockPos> changes() {
        return List.copyOf(this.changes);
    }

    /**
     * Returns the comparator notifications the farm sent during the last tick.
     *
     * @return the positions that were told about a changed output signal
     */
    List<BlockPos> signals() {
        return List.copyOf(this.signals);
    }

    /**
     * Returns the park state of a hopper.
     *
     * @param pos position of the hopper
     * @return the state, see {@link HopperPark}
     */
    byte parkState(final BlockPos pos) {
        return this.hopperAt(pos).tuff$parkState;
    }

    /**
     * Returns a hopper of the farm.
     *
     * @param pos position of the hopper
     * @return the hopper
     */
    HopperBlockEntity hopperAt(final BlockPos pos) {
        return (HopperBlockEntity) this.blocks.get(pos);
    }

    /**
     * Returns a container of the farm.
     *
     * @param pos position of the container
     * @return the container
     */
    Container containerAt(final BlockPos pos) {
        return (Container) this.blocks.get(pos);
    }

    /**
     * Replaces the region ownership rule, so a gate can describe a border.
     *
     * @param rule the rule
     */
    void ownership(final HopperPark.Ownership rule) {
        this.ownership(rule, true);
    }

    /**
     * Replaces the ownership rule for both the park and the cluster cube check.
     *
     * @param rule region rule
     * @param cube whether the cluster cube check also owns its region
     */
    void ownership(final HopperPark.Ownership rule, final boolean cube) {
        HopperPark.ownership = rule;
        BlockEntityClusters.ownership = new BlockEntityClusters.Ownership() {

            @Override
            public boolean owns(final Level level, final BlockPos pos) {
                return rule.owns(level, pos);
            }

            @Override
            public boolean ownsCube(final Level level, final BlockPos origin, final int radius) {
                return cube;
            }
        };
    }

    /**
     * Replaces the spigot hopper check interval.
     *
     * @param interval ticks between two checks
     */
    void hopperCheck(final int interval) {
        setField(this.spigot, "hopperCheck", interval);
    }

    /**
     * Asks the park about one hopper without running the tick body, which is how a guard is checked
     * without letting the vanilla half of the tick unpack a loot table.
     *
     * @param pos position of the hopper
     * @return {@code true} when the hopper would sleep
     */
    boolean skips(final BlockPos pos) {
        return HopperPark.skipTick(this.level, pos, this.stateAt(pos), this.hopperAt(pos));
    }

    /**
     * Counts the entity lookups the hopper made, which a park must never cause.
     *
     * @return lookups so far
     */
    int entityLookups() {
        return this.entityLookups;
    }

    BlockState stateAt(final BlockPos pos) {
        return this.states.getOrDefault(pos, Blocks.AIR.defaultBlockState());
    }

    private <T extends BlockEntity> void place(final T block, final BlockState state) {
        block.setLevel(this.level);
        this.blocks.put(block.getBlockPos(), block);
        this.states.put(block.getBlockPos(), state);
    }

    private static byte[] content(final Container container) {
        final RegistryOps<Tag> ops = RegistryOps.create(NbtOps.INSTANCE, RegistryHelper.context().datapack().fullRegistries().lookup());
        final ListTag items = new ListTag();
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            final ItemStack stack = container.getItem(slot);
            if (stack.isEmpty()) {
                continue;
            }
            final CompoundTag entry = new CompoundTag();
            entry.putInt("Slot", slot);
            entry.put("Item", ItemStack.CODEC.encodeStart(ops, stack).getOrThrow());
            items.add(entry);
        }
        final CompoundTag root = new CompoundTag();
        root.put("Items", items);
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            NbtIo.writeUnnamedTag(root, out);
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
        return bytes.toByteArray();
    }

    /**
     * Renders the first difference between two container snapshots, for a failure message.
     *
     * @param expected the vanilla run
     * @param actual   the parked run
     * @return a readable description, or {@code null} when the two agree
     */
    static @Nullable String describe(final Map<BlockPos, byte[]> expected, final Map<BlockPos, byte[]> actual) {
        for (final Map.Entry<BlockPos, byte[]> entry : expected.entrySet()) {
            final byte[] other = actual.get(entry.getKey());
            if (other == null) {
                return entry.getKey() + ": missing in the parked run";
            }
            if (!Arrays.equals(entry.getValue(), other)) {
                return entry.getKey() + ": " + describe(entry.getValue(), other);
            }
        }
        if (actual.size() != expected.size()) {
            return "container count " + expected.size() + " against " + actual.size();
        }
        return null;
    }

    static @Nullable String describe(final byte[] expected, final byte[] actual) {
        final int length = Math.min(expected.length, actual.length);
        for (int index = 0; index < length; index++) {
            if (expected[index] != actual[index]) {
                return "byte " + index + ": expected 0x" + Integer.toHexString(expected[index] & 0xFF)
                    + ", got 0x" + Integer.toHexString(actual[index] & 0xFF);
            }
        }
        return expected.length == actual.length ? null : "length " + expected.length + " against " + actual.length;
    }

    /**
     * Counts the items a container holds.
     *
     * @param container container to read
     * @return the sum of the stack sizes
     */
    static int items(final Container container) {
        int total = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            total += container.getItem(slot).getCount();
        }
        return total;
    }

    /**
     * Counts every item in the farm, across every container.
     *
     * @return the item total
     */
    int totalItems() {
        int total = 0;
        for (final BlockEntity block : this.blocks.values()) {
            if (block instanceof Container container) {
                total += items(container);
            }
        }
        return total;
    }

    /**
     * Builds the world configuration the hopper reads: the three hopper settings, with Paper's defaults.
     *
     * @return the configuration
     */
    private static WorldConfiguration paperConfig() {
        final WorldConfiguration config = Mockito.mock(WorldConfiguration.class);
        final WorldConfiguration.Hopper hopper = inner(WorldConfiguration.Hopper.class, config);
        hopper.cooldownWhenFull = true;
        hopper.disableMoveEvent = false;
        hopper.ignoreOccludingBlocks = true;
        setField(config, "hopper", hopper);
        return config;
    }

    private static <T> T inner(final Class<T> type, final WorldConfiguration outer) {
        try {
            final Constructor<T> constructor = type.getDeclaredConstructor(WorldConfiguration.class);
            constructor.setAccessible(true);
            return constructor.newInstance(outer);
        } catch (final ReflectiveOperationException failure) {
            throw new IllegalStateException("cannot build " + type.getSimpleName(), failure);
        }
    }

    private static void setField(final Object holder, final String name, final Object value) {
        try {
            field(holder, name).set(holder, value);
        } catch (final IllegalAccessException failure) {
            throw new IllegalStateException("cannot write " + name + " on " + holder.getClass().getSimpleName(), failure);
        }
    }

    private static Field field(final Object holder, final String name) {
        try {
            final Field field = holder.getClass().getField(name);
            field.setAccessible(true);
            return field;
        } catch (final NoSuchFieldException failure) {
            throw new IllegalStateException("no field " + name + " on " + holder.getClass().getSimpleName(), failure);
        }
    }

    /**
     * Subtracts one reading of the counters from another, so a gate can talk about one run.
     *
     * @param before counters before the run
     * @param after  counters after the run
     * @return the difference
     */
    static HopperParkMetrics.Snapshot since(final HopperParkMetrics.Snapshot before, final HopperParkMetrics.Snapshot after) {
        final Map<HopperParkMetrics.WakeReason, Long> wakes = new EnumMap<>(HopperParkMetrics.WakeReason.class);
        for (final HopperParkMetrics.WakeReason reason : HopperParkMetrics.WakeReason.values()) {
            wakes.put(reason, after.wakes().getOrDefault(reason, 0L) - before.wakes().getOrDefault(reason, 0L));
        }
        return new HopperParkMetrics.Snapshot(
            after.parks() - before.parks(),
            after.parkedFullTicks() - before.parkedFullTicks(),
            after.parkedEmptyTicks() - before.parkedEmptyTicks(),
            wakes,
            after.refused() - before.refused(),
            after.failures() - before.failures()
        );
    }

    /**
     * Formats the parity line the gate prints.
     *
     * @param ticks    ticks both runs took
     * @param bytes    bytes compared
     * @param items    items in the farm
     * @param counters park counters of the parked run
     * @return one line
     */
    static String parityLine(final int ticks, final int bytes, final int items, final HopperParkMetrics.Snapshot counters) {
        return String.format(
            Locale.ROOT,
            "[tuff-be] parity: %d ticks, 0 mismatches, %d byte(s), %d item(s), %d park(s) / %d tick(s) skipped",
            ticks,
            bytes,
            items,
            counters.parks(),
            counters.parkedFullTicks() + counters.parkedEmptyTicks()
        );
    }
}
