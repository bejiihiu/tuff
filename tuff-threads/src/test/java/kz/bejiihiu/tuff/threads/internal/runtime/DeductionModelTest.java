package kz.bejiihiu.tuff.threads.internal.runtime;

import java.util.List;
import java.util.Map;
import java.util.Set;
import kz.bejiihiu.tuff.threads.CoverageLevel;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.PoolKind;
import kz.bejiihiu.tuff.threads.PoolSpec;
import kz.bejiihiu.tuff.threads.ResourceBudget;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.internal.impl.budget.BudgetDeductions;
import kz.bejiihiu.tuff.threads.internal.impl.budget.BudgetPlan;
import kz.bejiihiu.tuff.threads.internal.impl.budget.BudgetPlanner;
import kz.bejiihiu.tuff.threads.internal.impl.budget.FakeTopology;
import kz.bejiihiu.tuff.threads.internal.impl.budget.PoolBudget;
import kz.bejiihiu.tuff.threads.internal.spi.PoolSizeSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Locks the deduction model: what is deducted, from where, and what it does to the ledger.
 *
 * <p>Every topology here is fixed, so the numbers do not depend on the machine the test runs on.
 */
class DeductionModelTest {

    @Test
    void deductionsFollowTheLiveSizesOfThePools() {
        final BudgetDeductions deductions = DefaultPoolSpecs.deductions(
            settings(-1),
            live(Map.of(PoolId.REGION_EXECUTION, 4, PoolId.CHUNK_WORKER, 6, PoolId.CHUNK_IO, 2))
        );

        assertEquals(4, deductions.regionThreads());
        assertEquals(6, deductions.chunkThreads());
        assertEquals(2, deductions.ioThreads());
        assertEquals(12, deductions.totalThreads());
        assertTrue(deductions.settled(), "every lane reported its own size");
        assertTrue(deductions.provisional().isEmpty(), () -> "unexpected fallbacks: " + deductions.provisional());
    }

    @Test
    void theDeductionsReachTheLedgerOnce() {
        final ThreadManagementSettings settings = settings(-1);
        final BudgetPlan plan = plan(
            32,
            DefaultPoolSpecs.deductions(
                settings,
                live(Map.of(PoolId.REGION_EXECUTION, 4, PoolId.CHUNK_WORKER, 6, PoolId.CHUNK_IO, 2))
            ),
            DefaultPoolSpecs.collect(settings)
        );

        assertEquals(25, plan.ceilingCores(), "32 cores at the documented 80% rule");
        assertEquals(4, plan.regionCores());
        assertEquals(6, plan.chunkCores());
        assertEquals(2, plan.ioCores());
        assertEquals(1, plan.reservedCores());
        assertEquals(11, plan.usableCores(), "25 = 4 region + 6 chunk + 2 io + 1 reserve + 1 network + 11 usable");
        assertTrue(
            plan.ledger().contains("region 4") && plan.ledger().contains("chunk 6") && plan.ledger().contains("io 2"),
            plan.ledger()
        );
    }

    @Test
    void anAutomaticRegionCountResolvesToTheDetectedThreadsNotZero() {
        final BudgetDeductions deductions = DefaultPoolSpecs.deductions(
            settings(-1),
            live(Map.of(PoolId.REGION_EXECUTION, 6, PoolId.CHUNK_WORKER, 1, PoolId.CHUNK_IO, 1))
        );

        assertEquals(6, deductions.regionThreads(), "-1 means 'ask the scheduler', not 'deduct nothing'");
        assertTrue(deductions.settled());
    }

    @Test
    void aPoolThatCannotReportKeepsItsConfiguredNumberAndStaysProvisional() {
        // the ordering the server really has: the layer starts before the region scheduler exists, so the
        // only number available for the region lane is the one in the file
        final BudgetDeductions deductions = DefaultPoolSpecs.deductions(settings(3), PoolSizeSource.unknown());

        assertEquals(3, deductions.regionThreads());
        assertEquals(0, deductions.chunkThreads(), "no key exists for the chunk pools, so nothing is invented");
        assertEquals(0, deductions.ioThreads());
        assertFalse(deductions.settled());
        assertEquals(
            Set.of(PoolId.REGION_EXECUTION, PoolId.CHUNK_WORKER, PoolId.CHUNK_IO),
            deductions.provisional()
        );
        // and the plan says so instead of pretending the numbers are final
        final BudgetPlan plan = plan(16, deductions, DefaultPoolSpecs.collect(settings(3)));
        assertTrue(
            plan.degradedReasons().stream().anyMatch(reason -> reason.contains("deductions are provisional")),
            () -> "the fallback has to be visible, got " + plan.degradedReasons()
        );
    }

    @Test
    void anAutomaticRegionCountFallsBackToNothingUntilTheSchedulerAnswers() {
        final BudgetDeductions deductions = DefaultPoolSpecs.deductions(settings(-1), PoolSizeSource.unknown());

        assertEquals(0, deductions.regionThreads(), "there is no configured number to fall back to");
        assertFalse(deductions.settled(), "so the ledger keeps asking until the scheduler reports");
    }

    @Test
    void networkEventLoopsAreNotDeductedAsCores() {
        final ThreadManagementSettings settings = settings(-1);
        final Map<PoolId, Integer> sizes = Map.of(
            PoolId.REGION_EXECUTION, 4, PoolId.CHUNK_WORKER, 4, PoolId.CHUNK_IO, 1,
            // twice the core count is netty's default worker count: charging a core per loop would take
            // the whole machine before chunk work is even counted
            PoolId.NETWORK, 32
        );

        final BudgetDeductions deductions = DefaultPoolSpecs.deductions(settings, live(sizes));
        final BudgetPlan plan = plan(16, deductions, DefaultPoolSpecs.collect(settings));

        assertEquals(9, deductions.totalThreads(), "region 4 + chunk 4 + io 1, the loops are not cores");
        assertEquals(1, plan.criticalReserveCores(), "the network lane keeps its one guaranteed core");
    }

    @Test
    void managedComputeShrinksByExactlyTheDeductedLanes() {
        final ThreadManagementSettings settings = settings(-1);
        final List<PoolSpec> specs = engineSpecs(settings, -1);

        final BudgetPlan withoutLiveSizes = plan(16, BudgetDeductions.none(), specs);
        final BudgetPlan withLiveSizes = plan(
            16,
            DefaultPoolSpecs.deductions(
                settings,
                live(Map.of(PoolId.REGION_EXECUTION, 2, PoolId.CHUNK_WORKER, 4, PoolId.CHUNK_IO, 1))
            ),
            specs
        );

        assertEquals(9, withoutLiveSizes.usableCores(), "12 ceiling - 1 reserve - 1 region minimum - 1 network");
        assertEquals(3, withLiveSizes.usableCores(), "12 ceiling - 2 region - 4 chunk - 1 io - 1 reserve - 1 network");
        assertEquals(
            6,
            withoutLiveSizes.usableCores() - withLiveSizes.usableCores(),
            "the managed pools lose the threads the unmanaged lanes already run; the region minimum that used to "
                + "be held back is now paid by its own thread deduction instead"
        );
        assertEquals(9, withoutLiveSizes.pool(PoolId.COMPUTE).orElseThrow().capacity());
        assertEquals(3, withLiveSizes.pool(PoolId.COMPUTE).orElseThrow().capacity());
    }

    @Test
    void regionIsSubtractedOnceEvenWhenTheComputeCeilingIsConfiguredToo() {
        final ThreadManagementSettings settings = settings(4);
        final BudgetPlan plan = plan(
            16,
            DefaultPoolSpecs.deductions(
                settings,
                live(Map.of(PoolId.REGION_EXECUTION, 4, PoolId.CHUNK_WORKER, 3, PoolId.CHUNK_IO, 1))
            ),
            engineSpecs(settings, 4)
        );

        final int compute = plan.pool(PoolId.COMPUTE).orElseThrow().capacity();
        assertEquals(4, plan.regionCores());
        assertEquals(2, compute, "the configured compute ceiling is capped by what is left, not by the ceiling");
        assertEquals(
            plan.ceilingCores(),
            plan.regionCores() + plan.chunkCores() + plan.ioCores() + plan.reservedCores()
                + plan.criticalReserveCores() + compute,
            "a configured region size and a configured compute ceiling must not subtract the region twice"
        );
    }

    @Test
    void theLedgerRefusesToGrantMoreThanItHas() {
        final BudgetPlan plan = plan(8, BudgetDeductions.none(), List.of(
            shared(PoolId.of("alpha")), shared(PoolId.of("beta"))
        ));

        final int granted = plan.pools().stream()
            .filter(budget -> !budget.critical())
            .mapToInt(PoolBudget::capacity)
            .sum();
        assertTrue(granted <= plan.usableCores(), () -> granted + " granted of " + plan.usableCores());
        assertTrue(
            plan.degradedReasons().stream().anyMatch(reason -> reason.contains("Σ caps of the shared pools")),
            () -> "expected the overcommit with numbers, got " + plan.degradedReasons()
        );
    }

    @Test
    void aPlanThatWouldGrantMoreThanItHasCannotBeConstructed() {
        assertThrows(
            IllegalArgumentException.class,
            () -> new BudgetPlan(
                8, 6, 0, 0, 0, 1, 0, 4, 4,
                List.of(
                    new PoolBudget(PoolId.COMPUTE, PoolKind.COMPUTE, 1, 3, 0, true),
                    new PoolBudget(PoolId.SERVICE, PoolKind.SERVICE, 1, 3, 0, true)
                ),
                List.of()
            ),
            "the constructor is the last line of defence against a ledger that hands out cores it lacks"
        );
    }

    private static ThreadManagementSettings settings(final int regionThreads) {
        return new ThreadManagementSettings(
            ThreadManagementSettings.Resources.defaults(),
            ThreadManagementSettings.Lifecycle.defaults(),
            new ThreadManagementSettings.RegionExecution(
                ThreadManagementSettings.RegionScheduler.EDF,
                regionThreads,
                ThreadManagementSettings.RegionExecution.Kairos.defaults(),
                false
            ),
            ThreadManagementSettings.AsyncCompute.defaults(),
            ThreadManagementSettings.Pools.defaults(),
            ThreadManagementSettings.Metrics.defaults()
        );
    }

    private static PoolSizeSource live(final Map<PoolId, Integer> sizes) {
        return pool -> sizes.getOrDefault(pool, PoolSizeSource.UNKNOWN);
    }

    /**
     * The canonical pool set with the compute lane registered the way the adapter registers it at L4.
     *
     * @param settings   effective configuration
     * @param maxThreads compute ceiling, or {@code -1} for the automatic one
     * @return the pool specs
     */
    private static List<PoolSpec> engineSpecs(final ThreadManagementSettings settings, final int maxThreads) {
        final PoolSpec compute = new PoolSpec(
            PoolId.COMPUTE, PoolKind.COMPUTE, "tuff-compute", "compute workers", 1, maxThreads,
            CoverageLevel.L4, ResourceBudget.elastic(1.0d, 0)
        );
        return DefaultPoolSpecs.collect(settings).stream()
            .map(spec -> spec.id().equals(PoolId.COMPUTE) ? compute : spec)
            .toList();
    }

    private static PoolSpec shared(final PoolId id) {
        return new PoolSpec(
            id, PoolKind.COMPUTE, "test", "shared pool " + id, 1, -1, CoverageLevel.L3,
            ResourceBudget.defaults()
        );
    }

    private static BudgetPlan plan(
        final int cores,
        final BudgetDeductions deductions,
        final List<PoolSpec> specs
    ) {
        return new BudgetPlanner(new FakeTopology(cores), ThreadManagementSettings.Resources.defaults(), deductions)
            .plan(specs);
    }
}
