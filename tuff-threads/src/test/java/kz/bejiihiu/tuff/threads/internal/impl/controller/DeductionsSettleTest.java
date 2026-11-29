package kz.bejiihiu.tuff.threads.internal.impl.controller;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import kz.bejiihiu.tuff.threads.CoverageLevel;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.PoolKind;
import kz.bejiihiu.tuff.threads.PoolSpec;
import kz.bejiihiu.tuff.threads.ResourceBudget;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.internal.impl.budget.BudgetDeductions;
import kz.bejiihiu.tuff.threads.internal.impl.budget.FakeTopology;
import kz.bejiihiu.tuff.threads.internal.impl.registry.ThreadRegistryImpl;
import kz.bejiihiu.tuff.threads.internal.testing.FakePoolRegistry;
import kz.bejiihiu.tuff.threads.internal.testing.RecordingEventSink;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves the ordering the running server has: no pool reports its size when the ledger is built, and the
 * live numbers arrive a moment later.
 */
class DeductionsSettleTest {

    private final FakeTopology topology = new FakeTopology(16);
    private final FakePoolRegistry registry = new FakePoolRegistry();
    private final RecordingEventSink sink = new RecordingEventSink();
    private final FakeClock clock = new FakeClock();
    private final AtomicReference<BudgetDeductions> reading = new AtomicReference<>(BudgetDeductions.none());
    private final AtomicInteger reads = new AtomicInteger();

    @Test
    void theLedgerUsesTheLiveSizesOnceAndThenKeepsThem() {
        final ResourceControllerImpl controller = this.controller();
        this.registry.register(compute());

        // startup: no pool has reported yet, so the ledger only knows the configured zeros
        assertEquals(11, controller.usableCores(), "12 ceiling - 1 reserve, nothing deducted yet");
        assertTrue(controller.deductions().provisional().contains(PoolId.CHUNK_WORKER));

        // the region scheduler and the chunk pools are up: the next read takes their own numbers
        this.reading.set(new BudgetDeductions(2, 4, 1));
        assertEquals(4, controller.usableCores(), "12 ceiling - 2 region - 4 chunk - 1 io - 1 reserve");
        assertTrue(controller.deductions().settled());
        final int settledReads = this.reads.get();

        // a later reading is never consulted: the pools do not resize after creation, so the ledger that
        // the engine was sized from is the one it keeps
        this.reading.set(new BudgetDeductions(1, 1, 1));
        assertEquals(4, controller.usableCores());
        assertEquals(settledReads, this.reads.get(), "a settled deduction set is never read again");
        assertEquals(4, controller.plan().chunkCores());
    }

    @Test
    void settlingRebuildsTheLedgerAndTellsTheOwner() {
        final ResourceControllerImpl controller = this.controller();
        this.registry.register(compute());
        final AtomicInteger notifications = new AtomicInteger();
        controller.addCapacityListener(notifications::incrementAndGet);

        this.reading.set(new BudgetDeductions(2, 4, 1));
        assertEquals(4, controller.usableCores());

        assertEquals(1, notifications.get(), "the engine has to hear that its budget shrank");
        assertEquals(4, controller.budget(PoolId.COMPUTE).orElseThrow().cores());
    }

    private ResourceControllerImpl controller() {
        return new ResourceControllerImpl(
            this.topology,
            this.registry,
            new ThreadRegistryImpl(this.sink),
            new ThreadManagementSettings.Resources(1, -1),
            () -> {
                this.reads.incrementAndGet();
                return this.reading.get();
            },
            this.clock,
            this.sink
        );
    }

    private static PoolSpec compute() {
        return new PoolSpec(
            PoolId.COMPUTE, PoolKind.COMPUTE, "tuff-compute", "compute workers", 1, -1,
            CoverageLevel.L4, ResourceBudget.elastic(1.0d, 0)
        );
    }
}
