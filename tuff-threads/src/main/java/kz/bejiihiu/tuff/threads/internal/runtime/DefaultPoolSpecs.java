package kz.bejiihiu.tuff.threads.internal.runtime;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import kz.bejiihiu.tuff.threads.CoverageLevel;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.PoolKind;
import kz.bejiihiu.tuff.threads.PoolSpec;
import kz.bejiihiu.tuff.threads.ResourceBudget;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.internal.impl.budget.BudgetDeductions;
import kz.bejiihiu.tuff.threads.internal.spi.PoolSizeSource;

/**
 * The pool set a freshly started manager registers.
 *
 * <p>The pool set a freshly started manager registers. Public because the canonical set is also what a
 * subsystem evaluates when the manager is not running: the compute engine keeps its own budget on a
 * failed thread layer, and it divides the same ledger over the same pools instead of inventing a second
 * formula.
 *
 * <p>Every canonical pool gets an entry, because a pool that is not registered has no snapshot, no
 * saturation and no ownership answer. Registration depth is a property of the pool, not of a key:
 * region execution, chunk generation, chunk IO and network are registered at
 * {@link CoverageLevel#L2} because the layer always creates and wraps their threads. Chat, the generic
 * background executor and short lived services stay at {@link CoverageLevel#L1} because Paper owns
 * them and exposes no hook to take them over - that is a real coverage statement, not a switch.
 *
 * <p>Compute is the exception that stays visible but shallow: this runtime cannot own the engine's
 * queue or its threads, so {@code compute} and {@code compute-virtual} are registered at
 * {@link CoverageLevel#L1} here. The compute adapter re-registers them at L4 once the engine hands its
 * threads over; until that happens the manager reports the gap instead of pretending it away.
 *
 * <p>Budgets are declared honestly. A pool the manager does not manage declares a zero core budget, so
 * the shared remainder is not silently split between pools that cannot use it yet; a pool that does
 * manage threads declares an elastic budget so its minimum stays satisfiable. The compute adapter
 * replaces its spec with a real budget when it registers at L4.
 */
public final class DefaultPoolSpecs {

    private DefaultPoolSpecs() {
    }

    /**
     * Builds the default registrations for a configuration.
     *
     * @param settings effective configuration
     * @return the pool descriptions, in id order when sorted by the registry
     */
    public static List<PoolSpec> collect(final ThreadManagementSettings settings) {
        final List<PoolSpec> specs = new ArrayList<>(9);
        specs.add(regionExecution(settings));
        specs.add(compute());
        specs.add(computeVirtual());
        specs.add(chunkWorker());
        specs.add(chunkIo());
        specs.add(network());
        specs.add(chat());
        specs.add(background());
        specs.add(service());
        return List.copyOf(specs);
    }

    /**
     * Derives the thread counts already claimed outside the managed budget.
     *
     * <p>The rule is "ask the lane, fall back to the file, report which one answered". A pool that is
     * already running threads knows its own size, and the configuration does not: Folia's tick count
     * lives in {@code paper-global.yml}, Moonrise's worker and IO counts live in a different file again,
     * and {@code region-execution.threads: -1} hands the decision to the regionizer. So the live reading
     * wins whenever a lane has one, and only a lane that cannot report yet - startup reaches this before
     * the region scheduler exists - uses the configured number, with {@code -1} meaning "not configured,
     * wait for the real count" rather than zero.
     *
     * <p>Lanes that deliberately do not deduct a thread each: netty event loops park in the selector and
     * their default count is twice the core count, so charging a core per loop would deduct more than the
     * machine has before chunk workers are even counted; the network pool keeps a guaranteed core through
     * {@link PoolKind#NETWORK} in the planner instead. The virtual lane holds no platform core at all, and
     * the chat, background and service pools are mostly idle and stay with Paper. Those exclusions are the
     * reason the sum below is "threads that each own a core", not "every thread in the process".
     *
     * @param settings effective configuration
     * @param sizes    live sizes of the pools that deduct, from their own probes
     * @return the deductions to hand to the controller
     * @throws NullPointerException if a reference is {@code null}
     */
    static BudgetDeductions deductions(final ThreadManagementSettings settings, final PoolSizeSource sizes) {
        Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(sizes, "sizes");
        final Set<PoolId> provisional = new LinkedHashSet<>(3);
        final int regionThreads = settings.regionExecution().threads() > 0
            ? settings.regionExecution().threads()
            : 0;
        final int region = lane(sizes, PoolId.REGION_EXECUTION, regionThreads, provisional);
        final int chunk = lane(sizes, PoolId.CHUNK_WORKER, 0, provisional);
        final int io = lane(sizes, PoolId.CHUNK_IO, 0, provisional);
        return new BudgetDeductions(region, chunk, io, provisional);
    }

    /**
     * Resolves one lane: the live size when the pool reports one, the configured number otherwise.
     *
     * @param sizes       live sizes
     * @param pool        lane to resolve
     * @param configured  configured thread count, zero when there is no key for the lane
     * @param provisional collector of the lanes that had to fall back
     * @return threads to deduct for the lane, not negative
     */
    private static int lane(
        final PoolSizeSource sizes,
        final PoolId pool,
        final int configured,
        final Set<PoolId> provisional
    ) {
        final int live = sizes.threads(pool);
        if (live > 0) {
            return live;
        }
        // the pool cannot answer yet, so the file answers for it. -1 there means "nobody knows yet",
        // which is why the lane stays provisional instead of turning into a silent zero
        provisional.add(pool);
        return Math.max(0, configured);
    }

    private static PoolSpec regionExecution(final ThreadManagementSettings settings) {
        final ThreadManagementSettings.RegionExecution region = settings.regionExecution();
        final int maxThreads = region.threads() > 0 ? region.threads() : -1;
        return new PoolSpec(
            PoolId.REGION_EXECUTION,
            PoolKind.REGION_EXECUTION,
            "folia",
            "region tick execution",
            1,
            maxThreads,
            CoverageLevel.L2,
            budgetFor(CoverageLevel.L2)
        );
    }

    private static PoolSpec compute() {
        return new PoolSpec(
            PoolId.COMPUTE,
            PoolKind.COMPUTE,
            "tuff-compute",
            "platform workers of the async compute engine",
            0,
            -1,
            CoverageLevel.L1,
            budgetFor(CoverageLevel.L1)
        );
    }

    private static PoolSpec computeVirtual() {
        return new PoolSpec(
            PoolId.COMPUTE_VIRTUAL,
            PoolKind.VIRTUAL,
            "tuff-compute",
            "virtual lane of the async compute engine",
            0,
            -1,
            CoverageLevel.L1,
            budgetFor(CoverageLevel.L1)
        );
    }

    private static PoolSpec chunkWorker() {
        return new PoolSpec(
            PoolId.CHUNK_WORKER,
            PoolKind.CHUNK,
            "folia",
            "chunk generation and maintenance workers",
            1,
            -1,
            CoverageLevel.L2,
            budgetFor(CoverageLevel.L2)
        );
    }

    private static PoolSpec chunkIo() {
        return new PoolSpec(
            PoolId.CHUNK_IO,
            PoolKind.IO,
            "folia",
            "chunk file IO workers",
            1,
            -1,
            CoverageLevel.L2,
            budgetFor(CoverageLevel.L2)
        );
    }

    private static PoolSpec network() {
        return new PoolSpec(
            PoolId.NETWORK,
            PoolKind.NETWORK,
            "netty",
            "network event loops",
            1,
            -1,
            CoverageLevel.L2,
            budgetFor(CoverageLevel.L2)
        );
    }

    private static PoolSpec chat() {
        return new PoolSpec(
            PoolId.CHAT,
            PoolKind.SERVICE,
            "paper",
            "chat decoration executor",
            0,
            -1,
            CoverageLevel.L1,
            budgetFor(CoverageLevel.L1)
        );
    }

    private static PoolSpec background() {
        return new PoolSpec(
            PoolId.BACKGROUND,
            PoolKind.SERVICE,
            "paper",
            "generic background worker pool",
            0,
            -1,
            CoverageLevel.L1,
            budgetFor(CoverageLevel.L1)
        );
    }

    private static PoolSpec service() {
        return new PoolSpec(
            PoolId.SERVICE,
            PoolKind.SERVICE,
            "tuff",
            "short lived server services",
            0,
            -1,
            CoverageLevel.L1,
            budgetFor(CoverageLevel.L1)
        );
    }

    private static ResourceBudget budgetFor(final CoverageLevel coverage) {
        // a pool the manager does not create threads for claims nothing, so the shared remainder stays
        // with the pools that can actually use it today
        return coverage.managesThreads()
            ? ResourceBudget.elastic(1.0d, 0)
            : ResourceBudget.fixed(0, 0);
    }
}
