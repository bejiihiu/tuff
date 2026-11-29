package kz.bejiihiu.tuff.api.compute;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import kz.bejiihiu.tuff.compute.ComputeRequest;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

/**
 * One pure computation a region may hand to the relief path.
 *
 * <p>A request names the region by a location, captures an immutable snapshot, computes a value from
 * it and delivers that value back on the region thread. The shape is deliberate: the compute body
 * runs on a pool worker that owns nothing, so it may only read what the snapshot holds, and the
 * completion callback is the only place allowed to touch the world.
 *
 * <pre>{@code
 * final ReliefRequest<Cells, Colours> request = ReliefRequest.<Cells, Colours>builder(this, location)
 *     .label("map-colour")
 *     .waitBudget(Duration.ofMillis(50))
 *     .snapshot(() -> capture(location))
 *     .compute(cells -> ColourMap.rebuild(cells))
 *     .complete(outcome -> {
 *         if (outcome instanceof ReliefOutcome.Applied<Colours> applied) {
 *             map.set(applied.value());
 *         }
 *     })
 *     .build();
 * }</pre>
 *
 * <p>A request is an immutable value once {@link Builder#build()} returns; the builder is not thread
 * safe and is meant to be used in one method.
 *
 * @param <S> type of the snapshot, immutable by contract
 * @param <R> type of the computed value
 */
public final class ReliefRequest<S, R> {

    /**
     * Maximum number of characters kept from a label.
     *
     * <p>Same rule as a compute task label: the value is trimmed, truncated to this length, and a
     * blank label means no label at all.
     */
    public static final int MAX_LABEL_LENGTH = ComputeRequest.MAX_LABEL_LENGTH;

    private final Plugin plugin;
    private final World world;
    private final int chunkX;
    private final int chunkZ;
    private final String label;
    private final @Nullable Duration waitBudget;
    private final Supplier<? extends S> snapshot;
    private final @Nullable LongSupplier snapshotVersion;
    private final Computation<S, R> compute;
    private final Consumer<? super ReliefOutcome<R>> complete;

    private ReliefRequest(final Builder<S, R> builder) {
        this.plugin = builder.plugin;
        this.world = builder.world;
        this.chunkX = builder.chunkX;
        this.chunkZ = builder.chunkZ;
        this.label = ComputeRequest.normalizeLabel(builder.label);
        this.waitBudget = builder.waitBudget;
        this.snapshot = Objects.requireNonNull(builder.snapshot, "snapshot");
        this.snapshotVersion = builder.snapshotVersion;
        this.compute = Objects.requireNonNull(builder.compute, "compute");
        this.complete = Objects.requireNonNull(builder.complete, "complete");
    }

    /**
     * Starts building a request for the region that owns a location.
     *
     * <p>The world and chunk coordinates are read immediately and stored, so mutating the
     * {@link Location} afterwards does not move the request to another region.
     *
     * @param plugin   plugin that owns the work; its callbacks stop once it is disabled
     * @param location location whose owning region should run the work
     * @param <S>      type of the snapshot
     * @param <R>      type of the computed value
     * @return a builder for the request
     * @throws NullPointerException if an argument is {@code null} or the location has no world
     */
    public static <S, R> Builder<S, R> builder(final Plugin plugin, final Location location) {
        Objects.requireNonNull(location, "location");
        final @Nullable World world = location.getWorld();
        if (world == null) {
            throw new NullPointerException("location must have a world");
        }
        return builder(plugin, world, location.getBlockX() >> 4, location.getBlockZ() >> 4);
    }

    /**
     * Starts building a request for the region that owns a chunk.
     *
     * @param plugin plugin that owns the work; its callbacks stop once it is disabled
     * @param world  world of the target region
     * @param chunkX chunk x coordinate of the target region
     * @param chunkZ chunk z coordinate of the target region
     * @param <S>    type of the snapshot
     * @param <R>    type of the computed value
     * @return a builder for the request
     * @throws NullPointerException if the plugin or the world is {@code null}
     */
    public static <S, R> Builder<S, R> builder(
        final Plugin plugin,
        final World world,
        final int chunkX,
        final int chunkZ
    ) {
        return new Builder<>(Objects.requireNonNull(plugin, "plugin"), Objects.requireNonNull(world, "world"), chunkX, chunkZ);
    }

    /**
     * Returns the plugin that owns the request.
     *
     * @return the plugin, never {@code null}
     */
    public Plugin plugin() {
        return this.plugin;
    }

    /**
     * Returns the world of the region that owns the request.
     *
     * @return the world, never {@code null}
     */
    public World world() {
        return this.world;
    }

    /**
     * Returns the chunk x coordinate that identifies the region.
     *
     * @return the chunk x coordinate
     */
    public int chunkX() {
        return this.chunkX;
    }

    /**
     * Returns the chunk z coordinate that identifies the region.
     *
     * @return the chunk z coordinate
     */
    public int chunkZ() {
        return this.chunkZ;
    }

    /**
     * Returns the normalized label of the request.
     *
     * <p>The label is a human readable name for the caller's own diagnostics and for the warnings
     * this API logs. It never affects scheduling, ordering, quotas or which consumer the work is
     * accounted to, and it does not split the relief counters: every relief request, whatever its
     * label, is counted under the {@code region-relief} consumer.
     *
     * @return the label, never {@code null} and empty when there is none
     */
    public String label() {
        return this.label;
    }

    /**
     * Returns the wait budget of the request, or {@code null} when it has none.
     *
     * <p>The budget bounds how long the caller is willing to wait for a result computed by the pool.
     * A result that arrives after it is discarded as {@link ReliefOutcome.Reason#EXPIRED} instead of
     * applied; work that ran inline is never expired, because the region already paid for it.
     *
     * <p>{@link Duration#ZERO} is a valid budget and means "do not hand this to anyone": the request
     * is refused before it reaches the pool. A budget is measured from the moment
     * {@link ReliefApi#submit(ReliefRequest)} is called, including the submission itself.
     *
     * @return the budget, or {@code null} for an unbounded wait
     */
    public @Nullable Duration waitBudget() {
        return this.waitBudget;
    }

    /**
     * Returns the source of the version this request's snapshot was taken from, or {@code null}.
     *
     * <p>When present, the version is read on the region thread at submission and again right before
     * the result would be applied. A version that moved in between makes the result
     * {@link ReliefOutcome.Reason#STALE}: it is dropped instead of applied.
     *
     * @return the version source, or {@code null} when the request is never stale
     */
    public @Nullable LongSupplier snapshotVersion() {
        return this.snapshotVersion;
    }

    /**
     * Returns the supplier of the snapshot.
     *
     * <p>It is called exactly once, on the region thread, before the request is handed to the pool.
     * Everything it returns is treated as immutable from then on, including the inline fallback:
     * the snapshot is part of the request, not something to re-read on a second attempt.
     *
     * @return the snapshot supplier, never {@code null}
     */
    public Supplier<? extends S> snapshot() {
        return this.snapshot;
    }

    /**
     * Returns the pure computation of the request.
     *
     * @return the computation, never {@code null}
     */
    public Computation<S, R> compute() {
        return this.compute;
    }

    /**
     * Returns the callback that receives the terminal outcome.
     *
     * @return the completion callback, never {@code null}
     */
    public Consumer<? super ReliefOutcome<R>> complete() {
        return this.complete;
    }

    /**
     * A pure computation over a snapshot, run off the region thread.
     *
     * <p>The body must not read or write world state, entities, inventories, chunk state or any
     * other object owned by a region, must not block on IO and must not wait for a region thread. A
     * thrown exception fails the request; it is never retried inline, because a body that failed
     * once would fail the same way and only cost region time.
     *
     * @param <S> type of the snapshot
     * @param <R> type of the computed value
     */
    @FunctionalInterface
    public interface Computation<S, R> {

        /**
         * Computes the value from the snapshot.
         *
         * @param snapshot the captured snapshot, never {@code null}
         * @return the computed value, never {@code null}
         * @throws Exception if the computation fails
         */
        R compute(S snapshot) throws Exception;
    }

    /**
     * Builder of one {@link ReliefRequest}.
     *
     * <p>Only {@link #snapshot(Supplier)}, {@link #compute(Computation)} and
     * {@link #complete(Consumer)} are required. The builder is mutable and not thread safe.
     *
     * @param <S> type of the snapshot
     * @param <R> type of the computed value
     */
    public static final class Builder<S, R> {

        private final Plugin plugin;
        private final World world;
        private final int chunkX;
        private final int chunkZ;
        private String label = "";
        private @Nullable Duration waitBudget;
        private @Nullable Supplier<? extends S> snapshot;
        private @Nullable LongSupplier snapshotVersion;
        private @Nullable Computation<S, R> compute;
        private @Nullable Consumer<? super ReliefOutcome<R>> complete;

        private Builder(final Plugin plugin, final World world, final int chunkX, final int chunkZ) {
            this.plugin = plugin;
            this.world = world;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }

        /**
         * Sets the human readable label used in diagnostics.
         *
         * @param label label text; blank means no label
         * @return this builder
         * @throws NullPointerException if {@code label} is {@code null}
         */
        public Builder<S, R> label(final String label) {
            this.label = Objects.requireNonNull(label, "label");
            return this;
        }

        /**
         * Sets the wait budget.
         *
         * <p>Omitting it means the caller waits as long as the relief path needs.
         *
         * @param budget how long the caller is willing to wait, {@link Duration#ZERO} to refuse the
         *               request outright
         * @return this builder
         * @throws NullPointerException     if {@code budget} is {@code null}
         * @throws IllegalArgumentException if {@code budget} is negative
         */
        public Builder<S, R> waitBudget(final Duration budget) {
            Objects.requireNonNull(budget, "budget");
            if (budget.isNegative()) {
                throw new IllegalArgumentException("waitBudget must not be negative, got " + budget);
            }
            this.waitBudget = budget;
            return this;
        }

        /**
         * Sets the source of the version the snapshot is taken from.
         *
         * <p>Without it the request is never considered stale. With it, a result computed from a
         * snapshot whose version moved on is dropped as {@link ReliefOutcome.Reason#STALE}.
         *
         * @param version supplier read on the region thread before and after the computation
         * @return this builder
         * @throws NullPointerException if {@code version} is {@code null}
         */
        public Builder<S, R> snapshotVersion(final LongSupplier version) {
            this.snapshotVersion = Objects.requireNonNull(version, "version");
            return this;
        }

        /**
         * Sets the snapshot supplier. Required.
         *
         * @param supplier supplier called once on the region thread
         * @return this builder
         * @throws NullPointerException if {@code supplier} is {@code null}
         */
        public Builder<S, R> snapshot(final Supplier<? extends S> supplier) {
            this.snapshot = Objects.requireNonNull(supplier, "supplier");
            return this;
        }

        /**
         * Sets the computation. Required.
         *
         * @param computation pure body run off the region thread
         * @return this builder
         * @throws NullPointerException if {@code computation} is {@code null}
         */
        public Builder<S, R> compute(final Computation<S, R> computation) {
            this.compute = Objects.requireNonNull(computation, "computation");
            return this;
        }

        /**
         * Sets the completion callback. Required.
         *
         * <p>The callback runs on the region thread, at most once per request, and it is the only
         * place a result may be applied to the world.
         *
         * @param callback consumer of the terminal outcome
         * @return this builder
         * @throws NullPointerException if {@code callback} is {@code null}
         */
        public Builder<S, R> complete(final Consumer<? super ReliefOutcome<R>> callback) {
            this.complete = Objects.requireNonNull(callback, "callback");
            return this;
        }

        /**
         * Builds the request.
         *
         * @return the immutable request
         * @throws NullPointerException if the snapshot, the computation or the completion callback
         *     was not set
         */
        public ReliefRequest<S, R> build() {
            return new ReliefRequest<>(this);
        }
    }
}
