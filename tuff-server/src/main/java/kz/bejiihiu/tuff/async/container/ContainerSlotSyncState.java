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
 *     synchronous loop itself when there is no usable result, and only then takes this tick's capture
 *     and submits it.</li>
 * </ol>
 *
 * <p>The order inside {@link #end} is what makes the pipeline correct rather than nearly correct: the
 * capture is taken after the sends of this tick, so the client projection it carries is the one the
 * next broadcast starts from. A capture taken before the sends would describe the client of one packet
 * ago, the worker would find the same difference again, and every applied packet would be sent a second
 * time on the following broadcast.
 *
 * <p>Only {@link #pending} crosses a thread boundary: it is written once by the completion callback of
 * the compute future and read once by {@link #begin}. Nothing else is touched off the region thread, so
 * no lock is needed and the menu is never reachable from a worker.
 */
public final class ContainerSlotSyncState {

    private final List<ContainerSlotDiff.SlotSnapshot> capture = new ArrayList<>();

    private final BitSet changedSlots = new BitSet();

    /**
     * Slots the remote side has no entry for.
     *
     * <p>Defensive: {@code addSlot} keeps the slot list and the remote slot list the same size, so a
     * capture should never meet one. If it does, the capture cannot say what the client holds and the
     * worker sends the slot.
     */
    private final BitSet noRemote = new BitSet();

    private final AtomicInteger inFlight = new AtomicInteger();

    private volatile @Nullable ContainerSlotRequest pending;

    private volatile @Nullable CompletableFuture<List<ContainerSlotDiff.Update>> inFlightFuture;

    /**
     * Copies of the stacks the loop read this tick, indexed by slot.
     *
     * <p>The patched loop records every slot in order, so there are no holes below {@link #recorded}.
     * Empty slots share {@code ItemStack.EMPTY}, whose {@code copy()} allocates nothing.
     */
    private ItemStack[] locals = new ItemStack[0];

    private int recorded;

    private @Nullable ContainerSetSlotEncoder encoder;

    private boolean capable;

    private boolean remoteChangedThisTick;

    private boolean remoteDirty;

    /**
     * Whether a capture was ever handed to the pool for this menu.
     *
     * <p>The difference between a first broadcast and a fallback: before the first capture there is no
     * result to apply because there was nothing to do yet, which is a warm up. Afterwards a missing
     * result means the pool did not answer, which is the fallback the counter is for.
     */
    private boolean attempted;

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
        this.noRemote.clear();
        this.capture.clear();
        this.recorded = 0;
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
     * would have compared. The copy is taken here, not at the end of the broadcast, so a listener that
     * mutates a stack later in the loop cannot change the value this tick compared.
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
        if (slot >= menu.remoteSlots.size()) {
            this.noRemote.set(slot);
        }
        if (slot >= this.locals.length) {
            this.grow(slot + 1);
        }
        this.locals[slot] = current.copy();
        this.recorded = Math.max(this.recorded, slot + 1);
    }

    /**
     * Finishes one broadcast.
     *
     * <p>Applies the result captured last tick when it is still current, otherwise lets the region run
     * the synchronous loop itself. Only then takes this tick's capture - after the sends, so its client
     * projection is the one the next broadcast starts from - and submits it.
     *
     * @param menu         menu being broadcast
     * @param synchronizer synchronizer of the menu, or {@code null}
     */
    public void end(final AbstractContainerMenu menu, final @Nullable ContainerSynchronizer synchronizer) {
        if (!this.capable) {
            this.recorded = 0;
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
            this.countUnused(result);
            this.fallback(menu);
        }
        this.snapshot(menu);
        this.submit(menu, synchronizer);
        this.recorded = 0;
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
        System.arraycopy(this.locals, 0, grown, 0, this.locals.length);
        this.locals = grown;
    }

    /**
     * Reads what the client is believed to have, resolving a hashed slot on the region when needed.
     *
     * @param remote  remote side of the slot
     * @param current copy of the live stack, as the loop read it
     * @return the projected stack, or {@code null} when the client is known to have something else
     */
    private static @Nullable ItemStack project(final RemoteSlot remote, final ItemStack current) {
        final @Nullable ItemStack projected = remote.projected();
        if (projected != null) {
            // the remote slot owns this copy, so the worker may hold on to it while the region replaces
            // its own reference: a force or a receive swaps the reference, it never mutates the stack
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
     * Counts a tick the async path could not serve.
     *
     * <p>A first broadcast has no result because nothing was ever submitted, which is the warm up of the
     * menu and not a refused offload. Every later tick without a result, and every result that arrived
     * too late, is the region doing the work the pool was supposed to do.
     *
     * @param result the result the tick had, {@code null} when there was none
     */
    private void countUnused(final @Nullable ContainerSlotRequest result) {
        if (result != null || this.attempted) {
            ContainerSlotSync.metrics().inlineFallback();
        } else {
            ContainerSlotSync.metrics().warmUp();
        }
    }

    /**
     * Runs the synchronous loop the menu would have run without this path.
     *
     * <p>Same stacks, same order, same synchronizer: the fallback is the vanilla loop, not an
     * approximation of it. The stacks are the copies the loop took, which is exactly what the vanilla
     * loop compared - {@code synchronizeSlotToRemote} copies again for the send.
     *
     * @param menu menu being broadcast
     */
    private void fallback(final AbstractContainerMenu menu) {
        for (int slot = 0; slot < this.recorded; slot++) {
            final ItemStack local = this.locals[slot];
            menu.synchronizeSlotToRemote(slot, local, local::copy);
        }
    }

    /**
     * Takes this tick's capture, after the sends of this tick.
     *
     * <p>Reading the projection here rather than in {@link #record} is the whole point of the ordering:
     * the projection of a slot the result just sent is the applied stack, so the worker does not find
     * the same difference again.
     *
     * @param menu menu being broadcast
     */
    private void snapshot(final AbstractContainerMenu menu) {
        this.capture.clear();
        for (int slot = 0; slot < this.recorded; slot++) {
            final ItemStack local = this.locals[slot];
            final @Nullable ItemStack remote = this.noRemote.get(slot)
                ? null
                : project(menu.remoteSlots.get(slot), local);
            if (remote != null && remote.isEmpty() && local.isEmpty()) {
                // empty on both sides, which is most slots of a chest most of the time
                continue;
            }
            this.capture.add(new ContainerSlotDiff.SlotSnapshot(slot, local, remote));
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
        this.attempted = true;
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
