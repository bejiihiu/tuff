package kz.bejiihiu.tuff.compute.bootstrap;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.PoolSpec;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.internal.impl.budget.BudgetDeductions;
import kz.bejiihiu.tuff.threads.internal.impl.budget.BudgetPlan;
import kz.bejiihiu.tuff.threads.internal.impl.budget.BudgetPlanner;
import kz.bejiihiu.tuff.threads.internal.impl.budget.PoolBudget;
import kz.bejiihiu.tuff.threads.internal.runtime.DefaultPoolSpecs;
import kz.bejiihiu.tuff.threads.internal.spi.TopologyView;

/**
 * The processor budget of an engine whose thread layer did not start.
 *
 * <p>This is not a second formula. It builds the same {@link BudgetPlanner} ledger the resource
 * controller builds - the same ceiling, the same deductions, the same reserve and the same critical
 * guarantee - over the same pool set ({@link DefaultPoolSpecs} plus the compute pools the adapter
 * declares) and answers the compute lane, exactly as {@link ComputeUtmiAdapter#processors()} does on a
 * running layer. A failure of the thread layer is why this class exists; it is not a mode a
 * configuration can select.
 *
 * <p>What it deliberately does not do: it registers nothing, creates no thread and leases nothing.
 * Without a manager there is nobody to lease to, so the engine only needs the number the ledger would
 * have handed it.
 *
 * <p>The one difference to the managed path is a pool that exists only when somebody registers it - the
 * sampler's refresher, for example. A thread that does not run also claims no core, so the plan here is
 * the plan of the threads that are really there.
 */
public final class StandaloneThreadBudget {

    private StandaloneThreadBudget() {
    }

    /**
     * Resolves the compute pool's processor budget from the one ledger.
     *
     * @param compute             compute configuration the engine runs with
     * @param relief              region relief configuration that owns the protected reserve
     * @param threads             thread configuration, read from the same file the layer reads
     * @param availableProcessors processors the JVM may use, at least one
     * @param regionThreads       tick threads that already exist, not negative
     * @param chunkThreads        chunk workers that already exist, not negative
     * @param ioThreads           chunk IO threads that already exist, not negative
     * @return the processor budget, never below the engine's {@code min-threads} floor
     * @throws NullPointerException     if a reference is {@code null}
     * @throws IllegalArgumentException if the processor or a thread count is negative
     */
    public static int processors(
        final ComputeSettings compute,
        final RegionReliefSettings relief,
        final ThreadManagementSettings threads,
        final int availableProcessors,
        final int regionThreads,
        final int chunkThreads,
        final int ioThreads
    ) {
        Objects.requireNonNull(compute, "compute");
        Objects.requireNonNull(relief, "relief");
        Objects.requireNonNull(threads, "threads");
        if (availableProcessors < 1) {
            throw new IllegalArgumentException(
                "availableProcessors must be at least 1, got " + availableProcessors
            );
        }
        // the numbers are live readings of threads that exist right now, so nothing here is provisional
        final BudgetDeductions deductions = new BudgetDeductions(regionThreads, chunkThreads, ioThreads);
        final BudgetPlan plan = new BudgetPlanner(topology(availableProcessors), threads.resources(), deductions)
            .plan(pools(threads, compute));
        final int capacity = plan.pool(PoolId.COMPUTE)
            .map(PoolBudget::capacity)
            .orElseThrow(() -> new IllegalStateException("the plan has no compute pool"));
        return Math.max(ComputeUtmiAdapter.reliefBudgetFloor(compute, relief), capacity);
    }

    /**
     * Builds the pool set the running layer would have.
     *
     * <p>The canonical entries come from {@link DefaultPoolSpecs}; the compute lane and the virtual
     * pump are replaced by the declarations the adapter registers, because that is what a running layer
     * does on top of the same canonical set.
     *
     * @param threads thread configuration
     * @param compute compute configuration
     * @return the pool descriptions
     */
    private static List<PoolSpec> pools(final ThreadManagementSettings threads, final ComputeSettings compute) {
        final List<PoolSpec> pools = new ArrayList<>(DefaultPoolSpecs.collect(threads));
        for (int index = 0; index < pools.size(); index++) {
            final PoolId id = pools.get(index).id();
            if (id.equals(PoolId.COMPUTE)) {
                pools.set(index, ComputeUtmiAdapter.computeSpec(compute));
            } else if (id.equals(PoolId.COMPUTE_VIRTUAL)) {
                pools.set(index, ComputeUtmiAdapter.virtualSpec(compute));
            }
        }
        return List.copyOf(pools);
    }

    /**
     * Wraps a fixed processor count as a topology view.
     *
     * @param availableProcessors processors the JVM may use, at least one
     * @return the view
     */
    private static TopologyView topology(final int availableProcessors) {
        return new TopologyView() {
            @Override
            public int availableProcessors() {
                return availableProcessors;
            }

            @Override
            public int totalCores() {
                return availableProcessors;
            }

            @Override
            public boolean numaAvailable() {
                return false;
            }

            @Override
            public int numaNodeCount() {
                return 1;
            }
        };
    }
}
