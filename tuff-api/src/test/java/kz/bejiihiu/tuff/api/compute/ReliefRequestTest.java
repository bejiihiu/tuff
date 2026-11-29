package kz.bejiihiu.tuff.api.compute;

import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Contract of {@link ReliefRequest}: what a caller may rely on once a request is built.
 */
class ReliefRequestTest {

    private final Plugin plugin = HandoffSubjects.plugin();
    private final World world = HandoffSubjects.world();

    @Test
    void theChunkOfALocationIsCapturedWhenTheBuilderIsCreated() {
        final Location location = new Location(this.world, 130.5d, 64.0d, -17.5d);

        final ReliefRequest<String, String> request = this.request(location);
        location.setX(4096.0d);
        location.setZ(4096.0d);

        assertEquals(8, request.chunkX(), "130 >> 4");
        assertEquals(-2, request.chunkZ(), "-18 >> 4 rounds towards the owning chunk");
        assertSame(this.world, request.world());
        assertSame(this.plugin, request.plugin());
    }

    @Test
    void negativeCoordinatesLandInTheNegativeChunk() {
        assertEquals(-1, this.request(new Location(this.world, -1.0d, 0.0d, -1.0d)).chunkX());
        assertEquals(-1, this.request(new Location(this.world, -16.0d, 0.0d, -16.0d)).chunkX());
        assertEquals(-2, this.request(new Location(this.world, -17.0d, 0.0d, -17.0d)).chunkX());
    }

    @Test
    void aLocationWithoutAWorldIsRejected() {
        assertThrows(NullPointerException.class, () -> ReliefRequest.builder(this.plugin, new Location(null, 0, 0, 0)));
    }

    @Test
    void theLabelIsTrimmedAndTruncatedLikeAComputeLabel() {
        assertEquals("map-colour", this.labelled("  map-colour  ").label());

        final String longLabel = "x".repeat(ReliefRequest.MAX_LABEL_LENGTH + 20);
        assertEquals(ReliefRequest.MAX_LABEL_LENGTH, this.labelled(longLabel).label().length());
    }

    @Test
    void aBlankLabelMeansNoLabel() {
        assertEquals("", this.labelled("   ").label());
        assertEquals("", this.request(new Location(this.world, 0, 0, 0)).label());
    }

    @Test
    void aNegativeBudgetIsRejected() {
        final ReliefRequest.Builder<String, String> builder = this.emptyBuilder();

        assertThrows(IllegalArgumentException.class, () -> builder.waitBudget(Duration.ofMillis(-1L)));
    }

    @Test
    void aZeroBudgetIsAValidPolicyAndSurvivesTheBuild() {
        final ReliefRequest<String, String> request = this.emptyBuilder()
            .snapshot(() -> "snapshot")
            .compute(value -> value)
            .complete(ignored -> { })
            .waitBudget(Duration.ZERO)
            .build();

        assertEquals(Duration.ZERO, request.waitBudget());
    }

    @Test
    void aRequestWithoutABudgetWaitsAsLongAsTheReliefPathNeeds() {
        assertNull(this.request(new Location(this.world, 0, 0, 0)).waitBudget());
    }

    @Test
    void aRequestWithoutAVersionIsNeverStale() {
        assertNull(this.request(new Location(this.world, 0, 0, 0)).snapshotVersion());
    }

    @Test
    void everyRequiredPartHasToBeSet() {
        assertThrows(NullPointerException.class, () -> this.emptyBuilder().build(), "snapshot is required");

        final ReliefRequest.Builder<String, String> withoutCompute = this.emptyBuilder().snapshot(() -> "snapshot");
        assertThrows(NullPointerException.class, withoutCompute::build, "compute is required");

        final ReliefRequest.Builder<String, String> withoutCallback = this.emptyBuilder()
            .snapshot(() -> "snapshot")
            .compute(value -> value);
        assertThrows(NullPointerException.class, withoutCallback::build, "the callback is required");
    }

    @Test
    void theBuilderStopsAffectingTheRequestOnceItIsBuilt() {
        final ReliefRequest.Builder<String, String> builder = this.emptyBuilder()
            .label("first")
            .snapshot(() -> "snapshot")
            .compute(value -> value)
            .complete(ignored -> { });

        final ReliefRequest<String, String> request = builder.build();
        builder.label("second");

        assertEquals("first", request.label(), "a request is immutable once built");
    }

    @Test
    void theSnapshotSupplierIsNotCalledWhileBuilding() {
        final AtomicInteger calls = new AtomicInteger();
        final ReliefRequest<String, String> request = this.emptyBuilder()
            .snapshot(() -> {
                calls.incrementAndGet();
                return "snapshot";
            })
            .compute(value -> value)
            .complete(ignored -> { })
            .build();

        assertEquals(0, calls.get(), "the snapshot belongs to the region thread, not to the builder");
        assertNotNull(request.snapshot());
    }

    private ReliefRequest<String, String> request(final Location location) {
        return ReliefRequest.<String, String>builder(this.plugin, location)
            .snapshot(() -> "snapshot")
            .compute(value -> value.toUpperCase(Locale.ROOT))
            .complete(ignored -> { })
            .build();
    }

    private ReliefRequest<String, String> labelled(final String label) {
        return ReliefRequest.<String, String>builder(this.plugin, this.world, 0, 0)
            .label(label)
            .snapshot(() -> "snapshot")
            .compute(value -> value)
            .complete(ignored -> { })
            .build();
    }

    private ReliefRequest.Builder<String, String> emptyBuilder() {
        return ReliefRequest.builder(this.plugin, this.world, 0, 0);
    }
}
