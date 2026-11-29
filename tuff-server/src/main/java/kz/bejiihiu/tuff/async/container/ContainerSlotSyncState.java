package kz.bejiihiu.tuff.async.container;

import java.time.Duration;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerSynchronizer;
import net.minecraft.world.inventory.RemoteSlot;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * Per menu state of the offloaded slot diff.
 *
 * <p>One instance lives on one {@code AbstractContainerMenu} for the life of that menu, which is what
 * makes the result of a capture attachable to the right menu without a map: a closed menu takes its
 * half finished capture with it, and a new menu can never apply an old result.
 *
 * <p>The tick protocol is three calls, all on the region thread that owns the menu:
 * <ol>
 *     <li>{@link #begin} decides whether the region runs the synchronous loop itself this tick, and
 *     whether a result captured last tick may be applied;</li>
 *     <li>{@link #record} takes the capture slot by slot, at the exact point the synchronous path would
 *     have read the slot, so a listener that mutates the inventory mid loop is seen exactly as vanilla
 *     would see it;</li>
 *     <li>{@link #end} applies the result - sending in the original slot order - or runs the
 *     synchronous loop itself when there is no usable result, then submits this tick's capture.</li>
 * </ol>
 *
 * <p>Only {@link #pending} crosses a thread boundary: it is written once by the completion callback of
 * the compute future and read once by {@link #begin}. Nothing else is touched off the region thread, so
 * no lock is needed and the menu is never reachable from a worker.
 */
public final class ContainerSlotSyncState {

    private final List<ContainerSlotDiff.SlotSnapshot> capture = new ArrayList<>();

    private final BitSet changedSlots = new BitSet();

    private final AtomicInteger inFlight = new AtomicInteger();

    private volatile @Nullable ContainerSlotRequest pending;

    private volatile @Nullable CompletableFuture<List<ContainerSlotDiff.Update>> inFlightFuture;

    private ItemStack[] liveStacks = new ItemStack[0];

    private int liveCount;

    private @Nullable ContainerSetSlotEncoder encoder;

    private boolean capable;

    private boolean remoteChangedThisTick;

    private boolean remoteDirty;

    private long broadcasts;

    private @Nullable ContainerSlotRequest taken;

    /**
     * Starts one broadcast.
     *
     * <p>Called before the slot loop, so that a capture taken at the end of the previous broadcast can
     * be applied to the state this broadcast is about to read.
     *
     * @param menu         menu being broadcast
     * @param synchronizer synchronizer of the menu, or {@code null} before one is attached
     * @param suppressed   whether remote updates are suppressed this tick
     * @return {@code true} when this tick must run the synchronous loop itself
     */
    public boolean begin(
        final AbstractContainerMenu menu,
        final @Nullable ContainerSynchronizer synchronizer,
        final boolean suppressed
    ) {
        this.broadcasts++;
        this.remoteChangedThisTick = this.remoteDirty;
        this.remoteDirty = false;
        this.changedSlots.clear();
        this.capture.clear();
        this.liveCount = 0;
        final @Nullable ContainerSetSlotEncoder writer = ContainerSlotSync.encoder();
        final @Nullable AsyncComputeScheduler scheduler = writer == null ? null : ContainerSlotSync.scheduler();
        this.encoder = writer;
        this.capable = synchronizer != null && !suppressed && writer != null && scheduler != null
            && scheduler.isRunning() && ContainerSlotSync.registered(scheduler);
        final @Nullable ContainerSlotRequest result = this.pending;
        this.pending = null;
        this.taken = null;
        if (!this.capable) {
            if (result != null) {
                ContainerSlotSync.metrics().staleDrop();
            }
            return true;
        }
        // whether the result is still usable is decided at the end of the loop, because the answer
        // depends on which slots moved during this tick
        this.taken = result;
        return false;
    }

    /**
     * Captures one slot.
     *
     * <p>Called from the slot loop, after the listeners ran, with the live stack the synchronous path
     * would have compared. Nothing is copied when the slot is empty on both sides, which is the state of
     * most slots of a chest most of the time.
     *
     * @param menu    menu being broadcast
     * @param slot    slot index
     * @param current live stack of that slot
     * @param changed whether the listeners reported this slot as changed
     */
    public void record(final AbstractContainerMenu menu, final int slot, final ItemStack current, final boolean changed) {
        if (!this.capable) {
            return;
        }
        if (changed) {
            this.changedSlots.set(slot);
        }
        if (slot >= this.liveStacks.length) {
            this.grow(slot + 1);
        }
        this.liveStacks[slot] = current;
        this.liveCount = Math.max(this.liveCount, slot + 1);
        if (slot >= menu.remoteSlots.size()) {
            // the remote side has no slot for this index: unknown, which means the worker sends it
            this.capture.add(new ContainerSlotDiff.SlotSnapshot(slot, current.copy(), null));
            return;
        }
        final RemoteSlot remote = menu.remoteSlots.get(slot);
        final @Nullable ItemStack projected = project(remote, current);
        if (projected != null && projected.isEmpty() && current.isEmpty()) {
            return;
        }
        this.capture.add(new ContainerSlotDiff.SlotSnapshot(slot, current.copy(), projected));
    }

    /**
     * Finishes one broadcast.
     *
     * <p>Applies the result captured last tick when it is still current, otherwise lets the region run
     * the synchronous loop itself. Either way this tick's capture is submitted afterwards, so the next
     * broadcast has something to apply.
     *
     * @param menu         menu being broadcast
     * @param synchronizer synchronizer of the menu, or {@code null}
     */
    public void end(final AbstractContainerMenu menu, final @Nullable ContainerSynchronizer synchronizer) {
        if (!this.capable) {
            this.liveCount = 0;
            return;
        }
        final @Nullable ContainerSlotRequest result = this.taken;
        this.taken = null;
        if (this.usable(menu, result, synchronizer)) {
            this.apply(menu, Objects.requireNonNull(result, "result"), Objects.requireNonNull(synchronizer, "synchronizer"));
        } else {
            if (result != null) {
                ContainerSlotSync.metrics().staleDrop();
            }
            ContainerSlotSync.metrics().inlineFallback();
            this.fallback(menu);
            // the fallback just sent everything that differed, so the capture for the next tick is
            // empty: keeping the pre fallback projections would send the same slots twice
            this.capture.clear();
        }
        this.submit(menu, synchronizer);
        this.liveCount = 0;
    }

    /**
     * Reports that the remote side of some slot changed outside a send.
     *
     * <p>The client tells the server which slots it already has with every click, and Paper's slot
     * forcing does the same from the API side. Neither bumps the state id, so a capture taken before
     * that change is stale even though no packet left the server.
     */
    public void remoteChanged() {
        this.remoteDirty = true;
    }

    /**
     * Waits for the capture that is currently in flight.
     *
     * <p>Used by the parity gate to step the pipeline deterministically: submit, wait once, apply on the
     * next broadcast. The tick path never calls this and never blocks.
     *
     * @param timeout how long to wait
     * @return {@code true} when nothing is in flight anymore
     * @throws InterruptedException if the wait was interrupted
     */
    public boolean awaitIdle(final Duration timeout) throws InterruptedException {
        final @Nullable CompletableFuture<List<ContainerSlotDiff.Update>> future = this.inFlightFuture;
        if (future == null) {
            return true;
        }
        try {
            future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException _) {
            return false;
        } catch (ExecutionException _) {
            // the task failed; the counters have it and the region falls back on the next tick
            return true;
        }
    }

    private void grow(final int size) {
        final ItemStack[] grown = new ItemStack[size];
        System.arraycopy(this.liveStacks, 0, grown, 0, this.liveStacks.length);
        this.liveStacks = grown;
    }

    /**
     * Reads what the client is believed to have, resolving a hashed slot on the region when needed.
     *
     * @param remote  remote side of the slot
     * @param current live stack
     * @return the projected stack, or {@code null} when the client is known to have something else
     */
    private static @Nullable ItemStack project(final RemoteSlot remote, final ItemStack current) {
        final @Nullable ItemStack projected = remote.projected();
        if (projected != null) {
            return projected;
        }
        // the client sent a hash for this slot: resolving it is one comparison, which the synchronous
        // path would have done anyway, and it caches the resolution for the next tick
        return remote.matches(current) ? remote.projected() : null;
    }

    /**
     * Reports whether a result captured at the previous broadcast still describes this menu.
     *
     * <p>The content of a slot that is not part of the result does not matter: the capture of this tick
     * carries it and sends it with the next one. What matters is that no slot the result is about to
     * send moved again in the meantime, because then the packet would carry a value the menu no longer
     * has.
     *
     * @param menu         menu being broadcast
     * @param result       result captured at the previous broadcast, may be {@code null}
     * @param synchronizer synchronizer of the menu
     * @return {@code true} when the result may be applied
     */
    private boolean usable(
        final AbstractContainerMenu menu,
        final @Nullable ContainerSlotRequest result,
        final ContainerSynchronizer synchronizer
    ) {
        if (result == null || this.remoteChangedThisTick) {
            return false;
        }
        if (result.ordinal != this.broadcasts - 1
            || result.thread != Thread.currentThread()
            || result.synchronizer != synchronizer
            || result.stateId != menu.getStateId()
            || result.slotCount != menu.slots.size()) {
            return false;
        }
        for (final ContainerSlotDiff.Update update : result.updates) {
            if (this.changedSlots.get(update.slot())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Applies one result on the region, in the order the packets were numbered.
     *
     * @param menu         menu being broadcast
     * @param result       computed result
     * @param synchronizer synchronizer to send through
     */
    private void apply(
        final AbstractContainerMenu menu,
        final ContainerSlotRequest result,
        final ContainerSynchronizer synchronizer
    ) {
        final List<ContainerSlotDiff.Update> updates = result.updates;
        for (final ContainerSlotDiff.Update update : updates) {
            menu.remoteSlots.get(update.slot()).force(update.stack());
            synchronizer.sendSlotChange(menu, update.slot(), update.stack());
        }
        ContainerSlotSync.metrics().applied(updates.size(), ContainerSlotDiff.payloadBytes(updates));
    }

    /**
     * Runs the synchronous loop the menu would have run without this path.
     *
     * <p>Same stacks, same order, same synchronizer: the fallback is the vanilla loop, not an
     * approximation of it.
     *
     * @param menu menu being broadcast
     */
    private void fallback(final AbstractContainerMenu menu) {
        for (int slot = 0; slot < this.liveCount; slot++) {
            menu.synchronizeSlotToRemote(slot, this.liveStacks[slot], this.liveStacks[slot]::copy);
        }
    }

    /**
     * Hands this tick's capture to the pool.
     *
     * @param menu         menu being broadcast
     * @param synchronizer synchronizer of the menu
     */
    private void submit(final AbstractContainerMenu menu, final @Nullable ContainerSynchronizer synchronizer) {
        if (synchronizer == null || this.inFlight.get() != 0) {
            // one capture per menu in flight: more would only queue results nobody can apply
            return;
        }
        final @Nullable ContainerSetSlotEncoder writer = this.encoder;
        final @Nullable AsyncComputeScheduler scheduler = writer == null ? null : ContainerSlotSync.scheduler();
        if (writer == null || scheduler == null || !scheduler.isRunning()) {
            return;
        }
        final ContainerSlotRequest request = new ContainerSlotRequest(
            this.broadcasts,
            menu.getStateId(),
            menu.slots.size(),
            menu.containerId,
            Thread.currentThread(),
            synchronizer,
            List.copyOf(this.capture)
        );
        this.inFlight.incrementAndGet();
        ContainerSlotSync.metrics().capture();
        final CompletableFuture<List<ContainerSlotDiff.Update>> future;
        try {
            future = scheduler.submit(
                ContainerSlotSync.CONSUMER_ID,
                ComputeTaskType.CUSTOM,
                ComputePriority.NORMAL,
                new ContainerSlotDiffTask(request.containerId, request.stateId, request.slots, writer)
            );
        } catch (RuntimeException _) {
            // refused (queue full, consumer limit, shutting down) or rejected by a queue hook: either
            // way the work never reached the pool, so this tick simply stays synchronous
            this.inFlight.decrementAndGet();
            ContainerSlotSync.metrics().rejected();
            return;
        }
        // the waitable future completes after the callback published the result, not after the task
        // body: a reader that waits on it can tick again without racing the publication
        this.inFlightFuture = future.whenComplete((updates, failure) -> this.completed(request, updates, failure));
    }

    /**
     * Publishes a finished capture for the next broadcast, or counts the failure.
     *
     * @param request the capture that finished
     * @param updates computed updates, {@code null} when the task failed
     * @param failure failure of the task, {@code null} on success
     */
    private void completed(
        final ContainerSlotRequest request,
        final @Nullable List<ContainerSlotDiff.Update> updates,
        final @Nullable Throwable failure
    ) {
        try {
            if (failure != null || updates == null) {
                ContainerSlotSync.metrics().failed();
                return;
            }
            request.updates = updates;
            this.pending = request;
        } finally {
            this.inFlight.decrementAndGet();
        }
    }

    /**
     * One capture in flight: what the region saw, and what came back.
     */
    private static final class ContainerSlotRequest {

        private final long ordinal;
        private final int stateId;
        private final int slotCount;
        private final int containerId;
        private final Thread thread;
        private final ContainerSynchronizer synchronizer;
        private final List<ContainerSlotDiff.SlotSnapshot> slots;
        private volatile List<ContainerSlotDiff.Update> updates = List.of();

        private ContainerSlotRequest(
            final long ordinal,
            final int stateId,
            final int slotCount,
            final int containerId,
            final Thread thread,
            final ContainerSynchronizer synchronizer,
            final List<ContainerSlotDiff.SlotSnapshot> slots
        ) {
            this.ordinal = ordinal;
            this.stateId = stateId;
            this.slotCount = slotCount;
            this.containerId = containerId;
            this.thread = thread;
            this.synchronizer = synchronizer;
            this.slots = slots;
        }
    }
}
