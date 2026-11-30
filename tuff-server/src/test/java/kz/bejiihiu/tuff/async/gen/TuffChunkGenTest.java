package kz.bejiihiu.tuff.async.gen;

import ca.spottedleaf.concurrentutil.executor.PrioritisedExecutor;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gates the process wide half of the rental: the live registry, the close flag and the drain the
 * shutdown hook calls before the compute engine stops.
 */
class TuffChunkGenTest {

    private final RecordingExecutor fallback = new RecordingExecutor(2, "tuff-gen-drain");
    private RentedChunkExecutor adapter;

    @BeforeEach
    void openRental() {
        TuffChunkGen.openRental();
    }

    @AfterEach
    void cleanUp() {
        TuffChunkGen.openRental();
        if (this.adapter != null) {
            this.adapter.halt();
        }
        this.fallback.stop();
    }

    @Test
    void closeRentalRefusesEveryLaterRental() {
        this.adapter = this.adapter();
        assertFalse(TuffChunkGen.rentalClosed());
        assertTrue(TuffChunkGen.closeRental());
        assertFalse(TuffChunkGen.closeRental(), "closing twice is not an error, it just has no effect");
        assertTrue(TuffChunkGen.rentalClosed());
        assertFalse(this.adapter.canRent(), "a closed rental must not accept new rented work");
    }

    @Test
    void theDrainWaitsForARunningBodyAndReportsTheGap() throws Exception {
        this.adapter = this.adapter();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final PrioritisedExecutor.PrioritisedTask task =
            this.adapter.createTask(() -> {
                started.countDown();
                try {
                    release.await(5L, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
        assertTrue(task.queue());
        assertTrue(started.await(5L, TimeUnit.SECONDS));

        assertFalse(TuffChunkGen.awaitRentalDrain(Duration.ofMillis(50L)),
            "a body that is still running must make the drain report it did not finish");

        release.countDown();
        assertTrue(TuffChunkGen.awaitRentalDrain(Duration.ofSeconds(5L)));
        assertTrue(TuffChunkGen.rentalClosed());
    }

    @Test
    void theSnapshotAggregatesEveryLiveAdapter() {
        this.adapter = this.adapter();
        final ChunkGenStats empty = TuffChunkGen.snapshot();
        assertEquals(1, empty.worlds());
        assertEquals(0L, empty.rented());

        final PrioritisedExecutor.PrioritisedTask task =
            this.adapter.createTask(() -> {
            });
        assertTrue(task.queue());
        assertTrue(this.await(() -> this.adapter.snapshot().fallback() == 1L));
        assertTrue(TuffChunkGen.adapters().contains(this.adapter));
    }

    @Test
    void aClosedRentalStillRunsTheBodyOnMoonrisesQueue() throws Exception {
        this.adapter = this.adapter();
        TuffChunkGen.closeRental();
        final CountDownLatch ran = new CountDownLatch(1);
        final PrioritisedExecutor.PrioritisedTask task =
            this.adapter.createTask(ran::countDown);
        assertTrue(task.queue());
        assertTrue(ran.await(5L, TimeUnit.SECONDS), "the fallback has to run the body once the rental is closed");
        assertEquals(0L, this.adapter.snapshot().rented());
        assertEquals(1L, this.adapter.snapshot().fallback());
    }

    @Test
    void theReportSaysWhenNothingWasRented() {
        final List<String> lines = ChunkGenReport.overview(ChunkGenStats.empty());
        assertEquals(3, lines.size());
        assertTrue(lines.get(0).contains("rented 0/0"));
        assertTrue(lines.get(2).contains("nothing rented yet"));
    }

    private RentedChunkExecutor adapter() {
        final RentedChunkExecutor created = new RentedChunkExecutor(
            ChunkGenPolicy.defaults(),
            this.fallback,
            this.fallback::halt,
            this.fallback::isActive,
            "drain-world",
            () -> null,
            () -> 2
        );
        TuffChunkGen.register(created);
        return created;
    }

    private boolean await(final BooleanSupplier condition) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
        }
        return condition.getAsBoolean();
    }
}
