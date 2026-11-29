package kz.bejiihiu.tuff.async.loot;

import com.destroystokyo.paper.loottable.PaperLootableInventoryData;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.time.Duration;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeConsumer;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.OverflowPolicy;
import kz.bejiihiu.tuff.compute.bootstrap.ComputeBootstrap;
import net.minecraft.advancements.triggers.CriteriaTriggers;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bukkit.craftbukkit.event.CraftEventFactory;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.event.world.LootGenerateEvent;
import org.jspecify.annotations.Nullable;

/**
 * The first unpack of a loot container: the roll on the compute pool, the application on the region,
 * always on.
 *
 * <p>An open rolls the container's loot table and writes the result into it, inside the tick that
 * handled the interaction. The roll is the expensive half - item construction, pool traversal and
 * functions such as {@code minecraft:enchant_randomly} that walk a registry - and it needs nothing
 * from the world but a seed, an origin and a luck value. This class snapshots those on the region,
 * hands the roll to a worker under the {@code loot-unpack} consumer at
 * {@link ComputePriority#LOW}, and finishes the unpack on the next access to the container: check
 * that the world did not move, fire {@code LootGenerateEvent}, place the stacks, advance the loot
 * criteria, mark the container changed.
 *
 * <p>An access either applies a roll that is already finished or rolls inline, so no reader ever sees
 * a container that is still empty, and no player ever waits: the region never blocks on the pool.
 * When the pool refuses, or a roll arrives after the container was unpacked by someone else, the
 * result is dropped and counted; the vanilla path then does what it would have done anyway.
 *
 * <p>Nothing here is configured and nothing can be switched off.
 */
public final class LootUnpack {

    /**
     * Consumer id this path submits under.
     *
     * <p>Stable because it appears in {@code /tuff compute consumers} and in the consumer policy file
     * keyed by id.
     */
    public static final String CONSUMER_ID = "loot-unpack";

    private static final Logger LOGGER = LogManager.getLogger("Tuff/Loot");

    /**
     * Policy of the loot consumer.
     *
     * <p>Half the pool at most: an unpack is rare and tiny, and it must never crowd out a region that
     * is waiting on real work. The queue is bounded, so a stalled pool costs refusals - which unpack
     * inline - instead of memory, and overflow is refused rather than satisfied by evicting another
     * container's roll, because an evicted roll would silently turn into an inline unpack.
     */
    private static final ConsumerPolicy POLICY = new ConsumerPolicy(
        ConsumerPolicy.ConcurrencyLimit.relative(0.5d),
        512,
        1.0d,
        OverflowPolicy.REJECT,
        Duration.ZERO
    );

    private static final ComputeConsumer CONSUMER = ComputeConsumer.of(
        CONSUMER_ID,
        Set.of(ComputeTaskType.CUSTOM),
        ComputePriority.LOW,
        POLICY
    );

    private static final LootUnpackMetrics METRICS = new LootUnpackMetrics();

    private static final Object REGISTRATION = new Object();

    /**
     * The engine a test bound, or {@code null} on a server.
     */
    private static final AtomicReference<AsyncComputeScheduler> BINDING = new AtomicReference<>();

    private LootUnpack() {
    }

    /**
     * Returns the counters of this path.
     *
     * @return the metrics
     */
    public static LootUnpackMetrics metrics() {
        return METRICS;
    }

    /**
     * Binds a private engine.
     *
     * <p>Only for tests: a running server reads {@link ComputeBootstrap} instead, so nothing in
     * production has to call this. A bound engine wins over the bootstrap for as long as it is bound,
     * and {@link #unbind()} restores the server path.
     *
     * @param scheduler engine the rolls are submitted to
     * @throws NullPointerException if the argument is {@code null}
     */
    public static void bind(final AsyncComputeScheduler scheduler) {
        BINDING.set(Objects.requireNonNull(scheduler, "scheduler"));
    }

    /**
     * Removes a binding installed by {@link #bind}.
     */
    public static void unbind() {
        BINDING.set(null);
    }

    /**
     * Reports the counters as the lines the command prints.
     *
     * @return the report lines, never empty
     */
    public static List<String> reportLines() {
        return METRICS.snapshot().lines();
    }

    /**
     * Replaces the vanilla unpack when this path can do it, otherwise lets it run.
     *
     * <p>Called at the top of {@code RandomizableContainer.unpackLootTable}, which is the single place
     * where a loot table becomes items. Returning {@code true} means the call is finished - either a
     * roll was applied, or one was submitted for the next access. Returning {@code false} means the
     * caller must run the vanilla body, which is the failure path for every refusal listed in
     * {@link LootUnpackMetrics.Reason}.
     *
     * @param container  container being unpacked
     * @param player     player who opened it, or {@code null} for a read that has no player
     * @param forceClear whether the caller asked for the table to be cleared even when replenish says
     *                   otherwise
     * @return {@code true} when the vanilla body must not run
     */
    public static boolean tryUnpack(
        final RandomizableContainer container,
        final @Nullable Player player,
        final boolean forceClear
    ) {
        final @Nullable ResourceKey<LootTable> key = container.getLootTable();
        if (key == null) {
            // already unpacked: the vanilla body is a no-op and there is nothing to move
            return false;
        }
        final @Nullable Level level = container.getLevel();
        if (!(level instanceof ServerLevel serverLevel)) {
            return false;
        }
        final @Nullable LootUnpackState state = container.lootUnpackState();
        if (state == null) {
            // a container without a state is one this path cannot track, like a decorated pot
            METRICS.inline(LootUnpackMetrics.Reason.UNSUPPORTED, false);
            return false;
        }
        if (!state.enter()) {
            // our own snapshot or our own placement is reading the container; the outer call owns it
            return true;
        }
        final long started = System.nanoTime();
        try {
            final LootUnpackState.@Nullable Finished finished = state.take();
            if (finished != null && finished.roll().generation() == state.generation()
                && apply(container, serverLevel, finished.opener(), forceClear, finished.roll())) {
                METRICS.applied(System.nanoTime() - started);
                return true;
            }
            final boolean dropped = finished != null;
            if (dropped) {
                // the roll described a container that moved on; whether this access then rolls inline or
                // resubmits is a separate decision and gets its own counter below
                METRICS.staleDrop();
            }

            if (state.busy()) {
                // a roll of this container is still running, and an access cannot wait for it
                state.invalidate();
                METRICS.inline(LootUnpackMetrics.Reason.IN_FLIGHT, dropped);
                return false;
            }

            if (player == null) {
                // isEmpty, getItem, a hopper, a comparator: the contents are needed right now
                METRICS.inline(LootUnpackMetrics.Reason.NO_PLAYER, dropped);
                return false;
            }

            final LootUnpackMetrics.@Nullable Reason refusal = refusal(container, serverLevel, state);
            if (refusal != null) {
                METRICS.inline(refusal, dropped);
                return false;
            }

            return submit(container, serverLevel, player, key, state, dropped);
        } finally {
            state.exit();
        }
    }

    /**
     * Returns the state of one container.
     *
     * <p>The container owns it: the block entity holds it in a field, so a container that is gone takes
     * its state with it and there is no map to keep in step with the world.
     *
     * @param container container being unpacked
     * @return its state, or {@code null} when the implementation has none
     */
    static @Nullable LootUnpackState stateOf(final RandomizableContainer container) {
        return container.lootUnpackState();
    }

    /**
     * Explains why this container must be unpacked on the region.
     *
     * @param container container being unpacked
     * @param level     level of the container
     * @param state     state of the container
     * @return the reason, or {@code null} when the roll may be moved
     */
    private static LootUnpackMetrics.@Nullable Reason refusal(
        final RandomizableContainer container,
        final ServerLevel level,
        final LootUnpackState state
    ) {
        if (level.paperConfig().lootables.autoReplenish) {
            // with auto replenish the table stays attached and the seed is reset: nothing one-shot
            return LootUnpackMetrics.Reason.REPLENISH;
        }
        if (container.getLootTableSeed() == 0L) {
            // vanilla reads a zero seed as "roll with the level random", which no snapshot can carry
            return LootUnpackMetrics.Reason.NO_SEED;
        }
        final @Nullable MinecraftServer server = level.getServer();
        if (server == null) {
            return LootUnpackMetrics.Reason.NO_ENGINE;
        }
        final @Nullable ResourceKey<LootTable> key = container.getLootTable();
        if (key == null) {
            return LootUnpackMetrics.Reason.MOVED;
        }
        final ReloadableServerRegistries.Holder loot = server.reloadableRegistries();
        final LootTable table = loot.getLootTable(key);
        if (state.failedFor(table)) {
            // a worker already threw on this table; a new instance means the registries were reloaded and
            // the container gets a fresh chance
            return LootUnpackMetrics.Reason.FAILED;
        }
        return LootTableScan.refusal(table, loot.lookup());
    }

    /**
     * Takes the snapshot of the container and hands the roll to the pool.
     *
     * @param container container being unpacked
     * @param level     level of the container
     * @param player    player who opened it
     * @param key       loot table key
     * @param state     state of the container
     * @param dropped   whether this access already dropped a stale roll
     * @return {@code true} when the roll was submitted
     */
    private static boolean submit(
        final RandomizableContainer container,
        final ServerLevel level,
        final Player player,
        final ResourceKey<LootTable> key,
        final LootUnpackState state,
        final boolean dropped
    ) {
        final @Nullable AsyncComputeScheduler scheduler = scheduler();
        if (scheduler == null || !scheduler.isRunning() || !registered(scheduler)) {
            METRICS.inline(LootUnpackMetrics.Reason.NO_ENGINE, dropped);
            return false;
        }
        final @Nullable MinecraftServer server = level.getServer();
        if (server == null) {
            METRICS.inline(LootUnpackMetrics.Reason.NO_ENGINE, dropped);
            return false;
        }
        final LootTable table = server.reloadableRegistries().getLootTable(key);
        final int size = container.getContainerSize();
        if (size <= 0) {
            METRICS.inline(LootUnpackMetrics.Reason.MOVED, dropped);
            return false;
        }
        final ItemStack[] contents = new ItemStack[size];
        final BitSet emptySlots = new BitSet(size);
        for (int slot = 0; slot < size; slot++) {
            // the container accessors call the unpack again; the guard of the state stops that
            final ItemStack stack = container.getItem(slot);
            contents[slot] = stack.isEmpty() ? ItemStack.EMPTY : stack.copy();
            if (stack.isEmpty()) {
                emptySlots.set(slot);
            }
        }
        final long seed = container.getLootTableSeed();
        final LootParams params = rollParams(container, level, player);
        final long generation = state.nextGeneration();
        final LootRollTask task = new LootRollTask(table, key, seed, generation, params, contents, emptySlots);
        state.expect(table, player);
        METRICS.submit();
        final CompletableFuture<LootRoll> future;
        try {
            future = scheduler.submit(CONSUMER_ID, ComputeTaskType.CUSTOM, ComputePriority.LOW, task);
        } catch (RuntimeException _) {
            // refused: queue full, consumer limit, shutting down. The work never reached the pool, so
            // this access simply stays synchronous
            state.abandon();
            METRICS.inline(LootUnpackMetrics.Reason.REFUSED, dropped);
            return false;
        }
        // the tracked future completes after the callback published the result, not after the body, so
        // a test that waits for it can step the pipeline without racing the publication
        state.track(future.whenComplete(state::publish));
        return true;
    }

    /**
     * Applies a finished roll to its container.
     *
     * <p>Everything vanilla does around the roll happens here, in vanilla's order: the loot criteria,
     * the table clear, the event, the placement. The placement is the plan the worker computed, so the
     * slots and the stacks are the ones {@code LootTable.fill} would have written.
     *
     * @param container  container being unpacked
     * @param level      level of the container
     * @param player     player who opened it, or {@code null}
     * @param forceClear whether the caller asked for the table to be cleared
     * @param roll       finished roll
     * @return {@code true} when the roll was applied
     */
    private static boolean apply(
        final RandomizableContainer container,
        final ServerLevel level,
        final @Nullable Player player,
        final boolean forceClear,
        final LootRoll roll
    ) {
        final @Nullable ResourceKey<LootTable> current = container.getLootTable();
        if (current == null || !current.equals(roll.key())) {
            // someone unpacked this container while the roll was running
            return false;
        }
        if (container.getLootTableSeed() != roll.seed() || container.getContainerSize() != roll.plan().length) {
            return false;
        }
        final @Nullable MinecraftServer server = level.getServer();
        if (server == null || server.reloadableRegistries().getLootTable(roll.key()) != roll.table()) {
            // the registries were reloaded: another table would answer now, so roll it inline
            return false;
        }
        if (!emptySlots(container).equals(roll.emptySlots())) {
            // the contents moved since the snapshot, so the planned slots are not the vanilla ones
            return false;
        }

        // the replenish decision comes before anything the region cannot take back: it is the only check
        // that can still refuse this roll, and the loot criterion must not fire for a fill that then
        // belongs to the vanilla path
        final @Nullable PaperLootableInventoryData data = container.lootableData();
        if (!(forceClear || data == null || data.shouldClearLootTable(container, PaperLootableInventoryData.CONTAINER, player))) {
            // the replenish bookkeeping keeps the table; this path only owns a one-shot fill
            return false;
        }
        if (player instanceof ServerPlayer serverPlayer) {
            // once per container: the table is cleared below, so no later access can reach this line
            METRICS.criteria();
            CriteriaTriggers.GENERATE_LOOT.trigger(serverPlayer, roll.key());
        }
        container.setLootTable(null);

        final LootParams params = eventParams(container, level, player);
        final LootContext context = new LootContext.Builder(params)
            .withOptionalRandomSource(RandomSource.create(roll.seed()))
            .create(Optional.empty());
        final ObjectArrayList<ItemStack> loot = new ObjectArrayList<>(roll.roll());
        // the event hands plugins mirror objects that ARE these stacks, so an in place edit rewrites the
        // roll itself: keep the pre event copy and compare against it, not against the mutated originals
        final List<ItemStack> beforeEvent = copyOf(roll.roll());
        final LootGenerateEvent event = CraftEventFactory.callLootGenerateEvent(container, roll.table(), context, loot, false);
        if (event.isCancelled()) {
            // vanilla clears the table and places nothing; the event's loot is gone with it
            METRICS.cancelled();
            container.setChanged();
            return true;
        }
        final ObjectArrayList<ItemStack> placed = event.getLoot().stream()
            .map(CraftItemStack::asNMSCopy)
            .collect(ObjectArrayList.toList());
        if (sameItems(placed, beforeEvent)) {
            place(container, roll);
        } else {
            // the event replaced or rewrote the loot, so the plan describes the wrong list: roll the same
            // table from the same seed again to leave the random where vanilla leaves it, and place the
            // list the event produced
            METRICS.replayed();
            final RandomSource random = RandomSource.create(roll.seed());
            roll.table().getRandomItems(roll.params(), random);
            roll.table().placeRolledItems(container, placed, random);
        }
        container.setChanged();
        return true;
    }

    private static List<ItemStack> copyOf(final List<ItemStack> stacks) {
        final List<ItemStack> copy = new ArrayList<>(stacks.size());
        for (final ItemStack stack : stacks) {
            copy.add(stack.copy());
        }
        return copy;
    }

    /**
     * Writes the planned stacks into the slots the worker planned for.
     *
     * @param container container being unpacked
     * @param roll      finished roll
     */
    private static void place(final RandomizableContainer container, final LootRoll roll) {
        final ItemStack[] plan = roll.plan();
        final BitSet slots = roll.emptySlots();
        for (int slot = slots.nextSetBit(0); slot >= 0; slot = slots.nextSetBit(slot + 1)) {
            if (slot >= plan.length) {
                break;
            }
            final ItemStack stack = plan[slot];
            if (!stack.isEmpty()) {
                container.setItem(slot, stack);
            }
        }
    }

    /**
     * Reports whether two loot lists carry the same stacks, which is how a modified event is spotted.
     *
     * @param first  list to compare
     * @param second list to compare
     * @return {@code true} when both lists hold the same items in the same order
     */
    private static boolean sameItems(final ObjectArrayList<ItemStack> first, final List<ItemStack> second) {
        if (first.size() != second.size()) {
            return false;
        }
        for (int index = 0; index < first.size(); index++) {
            if (!ItemStack.matches(first.get(index), second.get(index))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Reads which slots of the container are empty.
     *
     * @param container container to read
     * @return the empty slots
     */
    private static BitSet emptySlots(final RandomizableContainer container) {
        final int size = container.getContainerSize();
        final BitSet slots = new BitSet(size);
        for (int slot = 0; slot < size; slot++) {
            if (container.getItem(slot).isEmpty()) {
                slots.set(slot);
            }
        }
        return slots;
    }

    /**
     * Builds the parameters the roll runs with: the origin and the luck of the opener, nothing else.
     *
     * <p>{@code THIS_ENTITY} is deliberately not part of it. Vanilla adds it when a player opens a
     * container, and a table that could read it would then answer differently on a worker. Such a table
     * never gets here: {@link LootTableScan} refuses any table that names an entity, a block, a tool, a
     * damage source or a component source, and its allowlist contains no construct that reads one of
     * those parameters. What is left reads the origin and the luck, which are in these parameters.
     *
     * @param container container being unpacked
     * @param level     level of the container
     * @param player    player who opened it
     * @return the loot parameters of the roll
     */
    private static LootParams rollParams(
        final RandomizableContainer container,
        final ServerLevel level,
        final Player player
    ) {
        return new LootParams.Builder(level)
            .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(container.getBlockPos()))
            .withLuck(player.getLuck())
            .create(LootContextParamSets.CHEST);
    }

    /**
     * Builds the parameters the loot event runs with, which is exactly what vanilla hands it.
     *
     * @param container container being unpacked
     * @param level     level of the container
     * @param player    player who opened it, or {@code null}
     * @return the loot parameters of the event
     */
    private static LootParams eventParams(
        final RandomizableContainer container,
        final ServerLevel level,
        final @Nullable Player player
    ) {
        final LootParams.Builder builder = new LootParams.Builder(level)
            .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(container.getBlockPos()));
        if (player != null) {
            builder.withLuck(player.getLuck()).withParameter(LootContextParams.THIS_ENTITY, player);
        }
        return builder.create(LootContextParamSets.CHEST);
    }

    /**
     * Returns the engine the rolls go to.
     *
     * @return the bound engine, the running one, or {@code null} when there is none
     */
    static @Nullable AsyncComputeScheduler scheduler() {
        final @Nullable AsyncComputeScheduler bound = BINDING.get();
        if (bound != null) {
            return bound;
        }
        return ComputeBootstrap.status().engine().orElse(null);
    }

    /**
     * Makes sure the consumer is registered on the engine that is about to receive work.
     *
     * <p>Engine registration is idempotent by id, so the only cost on the hot path is the lookup. A
     * restarted engine simply gets the consumer back.
     *
     * @param scheduler engine the roll is submitted to
     * @return {@code true} when the consumer is registered and the roll may be submitted
     */
    static boolean registered(final AsyncComputeScheduler scheduler) {
        if (scheduler.consumer(CONSUMER_ID).isPresent()) {
            return true;
        }
        synchronized (REGISTRATION) {
            if (scheduler.consumer(CONSUMER_ID).isPresent()) {
                return true;
            }
            try {
                // a configured limit for this id wins over the built-in one
                final @Nullable ConsumerPolicy configured =
                    scheduler.settings().consumers().overrides().get(CONSUMER_ID);
                scheduler.registerConsumer(configured == null ? CONSUMER : CONSUMER.withPolicy(configured));
                LOGGER.info("Tuff loot: registered consumer {} for the loot unpack", CONSUMER_ID);
                return true;
            } catch (final RuntimeException failure) {
                LOGGER.warn("Tuff loot: could not register consumer {}; the unpack stays inline",
                    CONSUMER_ID, failure);
                return false;
            }
        }
    }
}
