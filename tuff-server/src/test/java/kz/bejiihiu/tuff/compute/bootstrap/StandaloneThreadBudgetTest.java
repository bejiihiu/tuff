package kz.bejiihiu.tuff.compute.bootstrap;

import kz.bejiihiu.tuff.compute.ComputeSettings;
import kz.bejiihiu.tuff.compute.RegionReliefSettings;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The budget of an engine whose thread layer failed to start.
 *
 * <p>Every number here comes from the one ledger ({@code BudgetPlanner}): ceiling, live deductions,
 * configured reserve and the critical guarantee. The whole point of the class is that there is no
 * second formula, so the tests pin the arithmetic against the ledger line and check the two properties
 * a second formula would break: one thread costs one core, and the lane the region scheduler deducted
 * is not subtracted again.
 */
class StandaloneThreadBudgetTest {

    private static final ComputeSettings COMPUTE = ComputeSettings.defaults();

    private static final ThreadManagementSettings THREADS = ThreadManagementSettings.defaults();

    /**
     * Relief with no protected reserve, so the engine floor stays {@code min-threads} and the ledger
     * arithmetic is what the assertions see.
     */
    private static final RegionReliefSettings NO_RESERVE =
        new RegionReliefSettings(8, 0, RegionReliefSettings.defaultConsumerPolicy());

    @Test
    void theNetworkLaneIsNotChargedFourCoresAnyMore() {
        // 32 cores: ceiling 25 = region 4 + chunk 6 + io 2 + reserve 1 + critical 1 + usable 11, and the
        // virtual pump holds one of those. The removed legacy formula said 25 - 4 - 6 - 2 - 4 = 9; the
        // ledger says 10, and not because a magic reserve disappeared but because the plan adds up
        assertEquals(10, StandaloneThreadBudget.processors(COMPUTE, NO_RESERVE, THREADS, 32, 4, 6, 2));
    }

    @ParameterizedTest
    @CsvSource({
        // cores, region, chunk, io, expected
        "32, 4, 6, 2, 10",
        "16, 2, 4, 1, 2",
        // no headroom left: the plan floors usable at one and the engine keeps its min-threads floor
        "8, 2, 2, 1, 2",
        // nothing deducted yet, which is the startup reading
        "16, 0, 0, 0, 8"
    })
    void theLedgerLineExplainsEveryNumber(
        final int cores,
        final int region,
        final int chunk,
        final int io,
        final int expected
    ) {
        assertEquals(
            expected,
            StandaloneThreadBudget.processors(COMPUTE, NO_RESERVE, THREADS, cores, region, chunk, io),
            "fixed topology: cores=" + cores + ", region=" + region + ", chunk=" + chunk + ", io=" + io
        );
    }

    @Test
    void oneThreadCostsExactlyOneCore() {
        final int base = StandaloneThreadBudget.processors(COMPUTE, NO_RESERVE, THREADS, 32, 4, 6, 2);

        // a lane that is deducted once loses exactly its own threads: a double subtraction would show
        // up as two cores per thread here
        assertEquals(
            base - 1,
            StandaloneThreadBudget.processors(COMPUTE, NO_RESERVE, THREADS, 32, 4, 7, 2),
            "one extra chunk worker"
        );
        assertEquals(
            base - 1,
            StandaloneThreadBudget.processors(COMPUTE, NO_RESERVE, THREADS, 32, 5, 6, 2),
            "one extra region thread"
        );
        assertEquals(
            base - 1,
            StandaloneThreadBudget.processors(COMPUTE, NO_RESERVE, THREADS, 32, 4, 6, 3),
            "one extra IO thread"
        );
    }

    @Test
    void theReliefReserveRaisesTheFloorAndIsNotASecondSubtraction() {
        final RegionReliefSettings reserve = new RegionReliefSettings(
            8, 1, RegionReliefSettings.defaultConsumerPolicy()
        );
        final int withoutReserve = StandaloneThreadBudget.processors(COMPUTE, NO_RESERVE, THREADS, 32, 4, 6, 2);
        final int withReserve = StandaloneThreadBudget.processors(COMPUTE, reserve, THREADS, 32, 4, 6, 2);

        // the ledger reserve is one core; the relief reserve is a floor over the budget, never a second
        // subtraction of the same core
        assertEquals(withoutReserve, withReserve, "the reserve is already inside the ceiling arithmetic");
        assertTrue(StandaloneThreadBudget.processors(COMPUTE, reserve, THREADS, 2, 0, 0, 0) >= 1);
    }

    @Test
    void aBrokenTopologyIsRefusedInsteadOfInventingACore() {
        assertThrows(
            IllegalArgumentException.class,
            () -> StandaloneThreadBudget.processors(COMPUTE, NO_RESERVE, THREADS, 0, 0, 0, 0)
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> StandaloneThreadBudget.processors(COMPUTE, NO_RESERVE, THREADS, 8, -1, 0, 0)
        );
    }
}
