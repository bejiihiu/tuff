package kz.bejiihiu.tuff.async.container;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import kz.bejiihiu.tuff.compute.AsyncComputeScheduler;
import kz.bejiihiu.tuff.compute.ComputeConsumer;
import kz.bejiihiu.tuff.compute.ComputePriority;
import kz.bejiihiu.tuff.compute.ComputeTaskType;
import kz.bejiihiu.tuff.compute.ConsumerPolicy;
import kz.bejiihiu.tuff.compute.OverflowPolicy;
import kz.bejiihiu.tuff.compute.bootstrap.ComputeBootstrap;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.MinecraftServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * The container slot diff: comparison and packet assembly on the compute pool, application on the
 * region, always on.
 *
 * <p>Vanilla compares every slot of every open menu against what the client is believed to have, every
 * tick, and builds a packet for each difference. The comparison walks item identity, count and every
 * component, which is the expensive half. This class takes a capture of that state on the region,
 * hands the comparison and the packet payload to a compute worker under the {@code container-sync}
 * consumer, and applies the result on the region at the next broadcast - in the original slot order,
 * through the same synchronizer, so the client cannot tell the difference.
 *
 * <p>Nothing here is configured and nothing can be switched off. When the pool refuses the work, is not
 * running, or the result arrives after the menu moved on, the region runs the synchronous path for that
 * tick: that is the failure path of an offload, not a mode.
 *
 * <p>The two things the pool stage needs from the server are the engine and the registries. The server
 * path reads both from the running server; {@link #bind} lets a test run the same code against its own
 * engine and registry access without starting a server.
 */
public final class ContainerSlotSync {

    /**
     * Consumer id this path submits under.
     *
     * <p>Stable because it appears in {@code /tuff compute consumers} and in the consumer policy file
     * keyed by id.
     */
    public static final String CONSUMER_ID = "container-sync";

    private static final Logger LOGGER = LogManager.getLogger("Tuff/Container");

    /**
     * Policy of the container consumer.
     *
     * <p>Half the pool at most: a container diff is tiny and must never crowd out a region that is
     * waiting on real work. The queue is bounded so a stalled pool costs refusals (which fall back
     * inline) instead of memory, and overflow is refused rather than satisfied by evicting another
     * menu's capture, because an evicted capture would silently turn into an inline tick.
     */
    private static final ConsumerPolicy POLICY = new ConsumerPolicy(
        ConsumerPolicy.ConcurrencyLimit.relative(0.5d),
        1024,
        1.0d,
        OverflowPolicy.REJECT,
        Duration.ZERO
    );

    private static final ComputeConsumer CONSUMER = ComputeConsumer.of(
        CONSUMER_ID,
        Set.of(ComputeTaskType.CUSTOM),
        ComputePriority.NORMAL,
        POLICY
    );

    private static final ContainerSyncMetrics METRICS = new ContainerSyncMetrics();

    private static final Object REGISTRATION = new Object();

    /**
     * The engine and the encoder a test bound, or {@code null} on a server.
     */
    private static final AtomicReference<Binding> BINDING = new AtomicReference<>();

    /**
     * Registry access the cached encoder was built for, so a new server instance rebuilds it.
     */
    private static volatile @Nullable RegistryAccess lastRegistries;

    private static volatile @Nullable ContainerSetSlotEncoder lastEncoder;

    private ContainerSlotSync() {
    }

    /**
     * Returns the counters of this path.
     *
     * @return the metrics
     */
    public static ContainerSyncMetrics metrics() {
        return METRICS;
    }

    /**
     * Binds a private engine and registry access.
     *
     * <p>Only for tests: a running server reads {@link ComputeBootstrap} and
     * {@link MinecraftServer#registryAccess()} instead, so nothing in production has to call this. A
     * bound engine wins over the bootstrap for as long as it is bound, and {@link #unbind()} restores
     * the server path.
     *
     * @param scheduler  engine the captures are submitted to
     * @param registries registries the payloads are encoded against
     * @throws NullPointerException if an argument is {@code null}
     */
    public static void bind(final AsyncComputeScheduler scheduler, final RegistryAccess registries) {
        Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(registries, "registries");
        BINDING.set(new Binding(scheduler, new ContainerSetSlotEncoder(registries)));
    }

    /**
     * Removes a binding installed by {@link #bind}.
     */
    public static void unbind() {
        BINDING.set(null);
        lastRegistries = null;
        lastEncoder = null;
    }

    /**
     * Returns the engine the captures go to.
     *
     * @return the bound engine, the running one, or {@code null} when there is none
     */
    static @Nullable AsyncComputeScheduler scheduler() {
        final @Nullable Binding bound = BINDING.get();
        if (bound != null) {
            return bound.scheduler();
        }
        return ComputeBootstrap.status().engine().orElse(null);
    }

    /**
     * Returns the payload encoder.
     *
     * <p>Bound once per registry access: binding the protocol is a cheap map build, but doing it per
     * tick per menu would not be.
     *
     * @return the encoder, or {@code null} when no registries are available yet
     */
    static @Nullable ContainerSetSlotEncoder encoder() {
        final @Nullable Binding bound = BINDING.get();
        if (bound != null) {
            return bound.encoder();
        }
        final @Nullable MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            // before the server exists there is nothing to encode against, and no menu either
            return null;
        }
        final RegistryAccess registries = server.registryAccess();
        final @Nullable ContainerSetSlotEncoder cached = lastEncoder;
        if (cached != null && lastRegistries == registries) {
            return cached;
        }
        final ContainerSetSlotEncoder created = new ContainerSetSlotEncoder(registries);
        lastRegistries = registries;
        lastEncoder = created;
        return created;
    }

    /**
     * Makes sure the consumer is registered on the engine that is about to receive work.
     *
     * <p>Engine registration is idempotent by id, so the only cost on the hot path is the lookup. A
     * restarted engine (reload, restart of the subsystem) simply gets the consumer back.
     *
     * @param scheduler engine the capture is submitted to
     * @return {@code true} when the consumer is registered and the capture may be submitted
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
                // a configured limit for this id wins over the built-in one; the consumer is
                // registered on the first tick of the first menu, which is after the settings loaded
                final @Nullable ConsumerPolicy configured = scheduler.settings().consumers().overrides().get(CONSUMER_ID);
                scheduler.registerConsumer(configured == null ? CONSUMER : CONSUMER.withPolicy(configured));
                LOGGER.info("Tuff containers: registered consumer {} for the slot diff", CONSUMER_ID);
                return true;
            } catch (final RuntimeException failure) {
                LOGGER.warn("Tuff containers: could not register consumer {}; the slot diff stays inline",
                    CONSUMER_ID, failure);
                return false;
            }
        }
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
     * The engine and encoder a test bound together.
     *
     * @param scheduler engine receiving captures
     * @param encoder   encoder of the payloads
     */
    private record Binding(AsyncComputeScheduler scheduler, ContainerSetSlotEncoder encoder) {
    }
}
