package kz.bejiihiu.tuff.async.loot;

import io.papermc.paper.configuration.WorldConfiguration;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.internal.engine.impl.ComputeSchedulers;
import kz.bejiihiu.tuff.compute.internal.util.ComputeClock;
import kz.bejiihiu.tuff.parity.Seeded;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.support.RegistryHelper;
import org.jspecify.annotations.Nullable;
import org.mockito.Mockito;

/**
 * Everything the loot unpack tests need to run the real thing without a server.
 *
 * <p>The loot tables are the loaded vanilla data pack, the random sources are vanilla's, the stacks
 * and their components are real, and the comparison is a serialized NBT tree. The only double is the
 * level: it answers the four reads the loot code makes of it - the registries, the enabled features,
 * the splitter setting and the server - and it is the same double on both sides of every comparison.
 */
final class LootFixture {

    /**
     * Chest tables whose tables read nothing but the origin, so the roll may leave the region.
     */
    static final List<ResourceKey<LootTable>> ROLLABLE = List.of(
        key("minecraft:chests/simple_dungeon"),
        key("minecraft:chests/nether_bridge"),
        key("minecraft:chests/stronghold_corridor"),
        key("minecraft:chests/end_city_treasure"),
        key("minecraft:chests/ancient_city"),
        key("minecraft:chests/shipwreck_supply"),
        key("minecraft:chests/bastion_treasure"),
        key("minecraft:chests/spawn_bonus_chest")
    );

    /**
     * A table that searches the world for a structure, so it can never run on a worker.
     */
    static final ResourceKey<LootTable> CONTEXT_TABLE = key("minecraft:chests/abandoned_camp_common_chest");

    private LootFixture() {
    }

    static ResourceKey<LootTable> key(final String id) {
        return ResourceKey.create(Registries.LOOT_TABLE, Identifier.parse(id));
    }

    static ReloadableServerRegistries.Holder loot() {
        return RegistryHelper.context().datapack().fullRegistries();
    }

    static LootTable table(final ResourceKey<LootTable> key) {
        return loot().getLootTable(key);
    }

    /**
     * Builds the level double every test rolls against.
     *
     * @param autoReplenish value of the paper lootables setting the path reads
     * @return a level that answers the loot code
     */
    static ServerLevel level(final boolean autoReplenish) {
        final MinecraftServer server = Mockito.mock(MinecraftServer.class);
        Mockito.when(server.reloadableRegistries()).thenReturn(loot());
        final ServerLevel level = Mockito.mock(ServerLevel.class);
        Mockito.when(level.getServer()).thenReturn(server);
        Mockito.when(level.registryAccess()).thenReturn(RegistryHelper.registryAccess());
        Mockito.when(level.enabledFeatures()).thenReturn(enabledFeatures());
        Mockito.when(level.paperConfig()).thenReturn(worldConfig(autoReplenish));
        Mockito.when(level.getRandom()).thenReturn(RandomSource.create(4242L));
        // the loot event hands the container's world to the plugin, and the bukkit context refuses a null one
        Mockito.when(level.getWorld()).thenReturn(Mockito.mock(CraftWorld.class));
        return level;
    }

    /**
     * Returns the server behind a level built by {@link #level}.
     *
     * @param level level double
     * @return its server
     */
    static MinecraftServer server(final ServerLevel level) {
        return level.getServer();
    }

    static FeatureFlagSet enabledFeatures() {
        return FeatureFlags.REGISTRY.allFlags();
    }

    /**
     * Builds the player a container open is recorded with.
     *
     * @return a player with no luck
     */
    static Player player() {
        return Mockito.mock(Player.class);
    }

    /**
     * Builds a server player, so the loot criterion path runs.
     *
     * <p>The trigger looks up the player's advancement listeners first and finds none, which is why the
     * mock never has to answer anything else.
     *
     * @return a server player with no advancements
     */
    static ServerPlayer serverPlayer() {
        final ServerPlayer player = Mockito.mock(ServerPlayer.class);
        Mockito.when(player.getAdvancements()).thenReturn(Mockito.mock(PlayerAdvancements.class));
        return player;
    }

    /**
     * Flips the Paper replenish setting of the level double.
     *
     * <p>Used to move a container into the "the table stays attached" mode between the submission and
     * the apply, which is the only way to reach that refusal with a deterministic test.
     *
     * @param level level double built by {@link #level(boolean)}
     * @param value new value of {@code lootables.auto-replenish}
     */
    static void autoReplenish(final ServerLevel level, final boolean value) {
        level.paperConfig().lootables.autoReplenish = value;
    }

    /**
     * Builds an empty chest that belongs to the given level.
     *
     * @param level level the chest thinks it lives in
     * @param key   loot table to attach, or {@code null} for none
     * @param seed  loot table seed
     * @return the chest
     */
    static ChestBlockEntity chest(final ServerLevel level, final @Nullable ResourceKey<LootTable> key, final long seed) {
        final ChestBlockEntity chest = new ChestBlockEntity(BlockPos.ZERO, Blocks.CHEST.defaultBlockState());
        chest.setLevel(level);
        // the chest is not actually placed in a level: this also makes the bukkit owner lookup answer null
        // instead of asking the level for a block state, which is what the loot event would do otherwise
        chest.real = false;
        if (key != null) {
            chest.setLootTable(key, seed);
        }
        return chest;
    }

    /**
     * Builds the parameters vanilla hands to a container fill.
     *
     * @param level  level of the container
     * @param player opener, or {@code null} for a read without a player
     * @return the parameters
     */
    static LootParams params(final ServerLevel level, final @Nullable Player player) {
        final LootParams.Builder builder = new LootParams.Builder(level)
            .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(BlockPos.ZERO));
        if (player != null) {
            builder.withLuck(player.getLuck()).withParameter(LootContextParams.THIS_ENTITY, player);
        }
        return builder.create(LootContextParamSets.CHEST);
    }

    /**
     * Serializes the contents of a container into NBT bytes.
     *
     * @param container container to read
     * @return the serialized slots, in slot order
     * @throws UncheckedIOException if the NBT stream cannot be written
     */
    static byte[] content(final Container container) {
        final RegistryOps<Tag> ops = RegistryOps.create(NbtOps.INSTANCE, loot().lookup());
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
     * Renders the first differing byte of two payloads, for a failure message.
     *
     * @param expected reference bytes
     * @param actual   candidate bytes
     * @return a readable description
     */
    static String describe(final byte[] expected, final byte[] actual) {
        final int length = Math.min(expected.length, actual.length);
        for (int index = 0; index < length; index++) {
            if (expected[index] != actual[index]) {
                return "byte " + index + ": expected 0x" + Integer.toHexString(expected[index] & 0xFF)
                    + ", got 0x" + Integer.toHexString(actual[index] & 0xFF);
            }
        }
        if (expected.length != actual.length) {
            return "length " + expected.length + " against " + actual.length;
        }
        return "identical";
    }

    /**
     * Builds the world configuration double: only the two settings the loot code reads.
     *
     * @param autoReplenish value of {@code lootables.auto-replenish}
     * @return the configuration
     */
    private static WorldConfiguration worldConfig(final boolean autoReplenish) {
        final WorldConfiguration config = Mockito.mock(WorldConfiguration.class);
        final WorldConfiguration.Lootables lootables = inner(WorldConfiguration.Lootables.class, config);
        lootables.autoReplenish = autoReplenish;
        final WorldConfiguration.Fixes fixes = inner(WorldConfiguration.Fixes.class, config);
        fixes.splitOverstackedLoot = true;
        set(config, "lootables", lootables);
        set(config, "fixes", fixes);
        return config;
    }

    private static void set(final Object holder, final String name, final @Nullable Object value) {
        try {
            field(holder, name).set(holder, value);
        } catch (final IllegalAccessException failure) {
            throw new IllegalStateException("cannot write " + name, failure);
        }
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

    private static Field field(final Object holder, final String name) {
        try {
            final Field field = holder.getClass().getField(name);
            field.setAccessible(true);
            return field;
        } catch (final NoSuchFieldException failure) {
            throw new IllegalStateException("no field " + name, failure);
        }
    }

    /**
     * Builds a level whose enabled feature set throws on the first read, then works.
     *
     * <p>The loot splitter asks the level for its feature set for every item, which makes the worker
     * throw on the first item and lets the same job succeed the next time.
     *
     * @return the level double
     */
    static ServerLevel levelThatFailsOnce() {
        final ServerLevel level = level(false);
        Mockito.when(level.enabledFeatures())
            .thenThrow(new IllegalStateException("the worker must not get this far"))
            .thenReturn(enabledFeatures());
        return level;
    }

    /**
     * Returns the tables of the vanilla chest directory, for the classification report.
     *
     * @return the keys, in a stable order
     */
    static List<ResourceKey<LootTable>> chestTables() {
        final List<ResourceKey<LootTable>> keys = new ArrayList<>();
        for (final String name : List.of(
            "abandoned_camp_common_chest", "abandoned_camp_secret_chest", "abandoned_mineshaft",
            "ancient_city_ice_box", "ancient_city", "bastion_bridge", "bastion_hoglin_stable", "bastion_other",
            "bastion_treasure", "buried_treasure", "desert_pyramid", "end_city_treasure", "igloo_chest",
            "jungle_temple_dispenser", "jungle_temple", "nether_bridge", "pillager_outpost", "ruined_portal",
            "shipwreck_map", "shipwreck_supply", "shipwreck_treasure", "simple_dungeon", "spawn_bonus_chest",
            "stronghold_corridor", "stronghold_crossing", "stronghold_library", "underwater_ruin_big",
            "underwater_ruin_small", "woodland_mansion"
        )) {
            keys.add(key("minecraft:chests/" + name));
        }
        return keys;
    }

    /**
     * Runs one seeded case: the same table and seed through vanilla's fill and through the offloaded
     * unpack.
     *
     * <p>The parameters are handed in instead of being rebuilt, because they are the same for every
     * case: a container at the origin, opened by a player without luck. That is what keeps the loop to
     * the roll and the comparison.
     *
     * @param level       level both containers live in
     * @param player      opener
     * @param eventParams parameters vanilla hands to a container fill, with the opener
     * @param baseSeed    seed of the case generator
     * @param caseIndex   case number
     * @return both containers, described
     * @throws InterruptedException if waiting for the roll was interrupted
     * @throws AssertionError       if the container has no state or the roll does not finish
     */
    static Case runCase(
        final ServerLevel level,
        final Player player,
        final LootParams eventParams,
        final long baseSeed,
        final int caseIndex
    ) throws InterruptedException {
        final Seeded seeded = Seeded.of(baseSeed).fork(caseIndex);
        final ResourceKey<LootTable> key = seeded.pick(ROLLABLE);
        final long lootSeed = 1L + seeded.nextLong(Long.MAX_VALUE - 1L);
        final LootTable table = table(key);

        final ChestBlockEntity reference = chest(level, null, 0L);
        table.fill(reference, eventParams, lootSeed);

        final ChestBlockEntity candidate = chest(level, key, lootSeed);
        final @Nullable LootUnpackState state = LootUnpack.stateOf(candidate);
        if (state == null) {
            throw new AssertionError("case " + caseIndex + ": the chest must own its unpack state");
        }
        candidate.unpackLootTable(player);
        final boolean deferred = candidate.getLootTable() != null;
        if (!state.awaitIdle(Duration.ofSeconds(30L))) {
            throw new AssertionError("case " + caseIndex + ": the roll must finish");
        }
        candidate.getItem(0);
        return new Case(
            caseIndex,
            lootSeed,
            key,
            content(reference),
            content(candidate),
            items(reference),
            items(candidate),
            deferred
        );
    }

    /**
     * Builds and starts the engine the gates roll on.
     *
     * @param label name the workers carry
     * @return a started engine
     */
    static AsyncComputeScheduler engine(final String label) {
        final int workers = 2;
        final ComputeSettings defaults = ComputeSettings.defaults();
        final ComputeSettings settings = new ComputeSettings(
            new ComputeSettings.Workers(workers, 1, workers, Duration.ofSeconds(5L), label),
            new ComputeSettings.QueueSettings(4096, defaults.queue().overflowPolicy()),
            defaults.scheduling(),
            new ComputeSettings.Consumers(ConsumerPolicy.defaults(), Map.of(), true),
            defaults.metrics(),
            defaults.adaptive(),
            ComputeSettings.Lanes.defaults(),
            Duration.ofSeconds(1L)
        );
        final AsyncComputeScheduler engine = ComputeSchedulers.create(settings, ComputeClock.system(), workers);
        engine.start();
        return engine;
    }

    /**
     * One case, both sides.
     *
     * @param index          case number
     * @param lootSeed       seed of the roll
     * @param key            table that was rolled
     * @param reference      container vanilla filled, as serialized NBT
     * @param candidate      container the offloaded path filled, as serialized NBT
     * @param referenceItems items vanilla placed
     * @param candidateItems items the offloaded path placed
     * @param deferred       whether the open left the roll for the next access
     */
    record Case(
        int index,
        long lootSeed,
        ResourceKey<LootTable> key,
        byte[] reference,
        byte[] candidate,
        int referenceItems,
        int candidateItems,
        boolean deferred
    ) {
    }
}
