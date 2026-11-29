package kz.bejiihiu.tuff.threads.internal.impl.controller;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import kz.bejiihiu.tuff.threads.CoverageLevel;
import kz.bejiihiu.tuff.threads.ExecutionPoolRegistry;
import kz.bejiihiu.tuff.threads.Lease;
import kz.bejiihiu.tuff.threads.LeaseRequest;
import kz.bejiihiu.tuff.threads.LeaseTimeoutException;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.PoolKind;
import kz.bejiihiu.tuff.threads.PoolSpec;
import kz.bejiihiu.tuff.threads.ResourceBudget;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.internal.impl.budget.BudgetDeductions;
import kz.bejiihiu.tuff.threads.internal.impl.budget.FakeTopology;
import kz.bejiihiu.tuff.threads.internal.impl.registry.ThreadRegistryImpl;
import kz.bejiihiu.tuff.threads.internal.testing.FakePoolRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the admission counter: the permit behind {@code resources.max-concurrent-tasks}.
 *
 * <p>Two properties matter and neither is about pool capacity. The global cap has to bite, and a
 * granted admission must not consume the pool's own permits - otherwise the compute engine's virtual
 * lane, whose work never touches a core, would be serialised by a CPU budget that is not about it.
 */
class ControllerAdmissionTest {

    private static final PoolId COMPUTE = PoolId.COMPUTE;

    private final FakeClock clock = new FakeClock();
    private final CountingSink sink = new CountingSink();

    @Test
    void theGlobalCapBoundsAdmissionsAndReportsTheTimeout() {
        final ResourceControllerImpl controller = this.controller(16, 2, 4);

        final Lease first = controller.admit(this.request());
        final Lease second = controller.admit(this.request());
        assertThrows(LeaseTimeoutException.class, () -> controller.admit(this.request()));
        assertEquals(1, this.sink.timeouts(), "a refused admission is a lease timeout the operator can see");

        first.release();
        final Lease third = controller.admit(this.request());
        third.release();
        second.release();
        assertEquals(1, this.sink.timeouts(), "only the refused request was reported");
    }

    @Test
    void admissionNeverTakesPoolCapacitySoALaneIsNotSerialisedByACoreBudget() {
        // capacity one, no global cap: four concurrent admissions must all be legal
        final ResourceControllerImpl controller = this.controller(16, -1, 1);

        final Lease[] leases = new Lease[4];
        for (int index = 0; index < leases.length; index++) {
            leases[index] = controller.admit(this.request());
        }

        assertEquals(0, controller.inUse(COMPUTE), "admission must not consume the pool's own permits");
        for (final Lease lease : leases) {
            lease.release();
        }
        assertEquals(0, this.sink.timeouts());
    }

    @Test
    void aBlockingAdmissionIsRejectedInsteadOfParkingAWorker() {
        final ResourceControllerImpl controller = this.controller(16, -1, 4);

        assertThrows(IllegalArgumentException.class, () -> controller.admit(
            new LeaseRequest(COMPUTE, this.deadline(), Duration.ofMillis(50L))
        ));
    }

    @Test
    void admissionIsCountedForTheSaturatedReportAndBalancesAfterRelease() {
        final ResourceControllerImpl controller = this.controller(16, 3, 4);
        final AtomicInteger held = new AtomicInteger();

        final Lease lease = controller.admit(this.request());
        held.incrementAndGet();
        assertTrue(lease.uid() > 0L);
        assertTrue(!lease.isReleased());

        lease.release();
        held.decrementAndGet();
        assertEquals(0, held.get());
        // the counter is back: the cap can be filled again from zero
        for (int index = 0; index < 3; index++) {
            controller.admit(this.request()).release();
        }
        assertEquals(0, this.sink.timeouts());
    }

    private ResourceControllerImpl controller(final int processors, final int maxConcurrentTasks, final int cores) {
        final ExecutionPoolRegistry registry = new FakePoolRegistry();
        registry.register(new PoolSpec(
            COMPUTE,
            PoolKind.COMPUTE,
            "async-compute",
            "background tasks",
            1,
            -1,
            CoverageLevel.L3,
            ResourceBudget.fixed(cores, 0)
        ));
        return new ResourceControllerImpl(
            new FakeTopology(processors),
            registry,
            new ThreadRegistryImpl(this.sink),
            new ThreadManagementSettings.Resources(1, maxConcurrentTasks),
            BudgetDeductions.none(),
            this.clock,
            this.sink
        );
    }

    private LeaseRequest request() {
        return LeaseRequest.immediate(COMPUTE, this.deadline());
    }

    private long deadline() {
        return this.clock.nanoTime() + Duration.ofSeconds(10).toNanos();
    }
}
