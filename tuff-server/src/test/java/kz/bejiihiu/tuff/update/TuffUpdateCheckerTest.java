package kz.bejiihiu.tuff.update;

import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The whole decision table of the update check, against a fake HTTP layer. Nothing here touches the
 * network: every answer is scripted, so a timeout, a 404 or garbage json is a plain fixture.
 */
@Timeout(15)
@NullMarked
class TuffUpdateCheckerTest {

    private static final Clock FIXED = Clock.fixed(Instant.parse("2026-11-29T00:00:00Z"), ZoneOffset.UTC);
    private static final Duration SUCCESS_TTL = Duration.ofMinutes(10);
    private static final Duration FAILURE_TTL = Duration.ZERO;

    private final List<String> warnings = new ArrayList<>();

    @Test
    void aNewerReleaseIsAnUpdate() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.43", false));

        final UpdateResult result = this.checker(transport, stable(42), FIXED).check();

        assertEquals(UpdateResult.Status.UPDATE_AVAILABLE, result.status());
        assertEquals("v26.3.build.43", result.remoteTag().orElseThrow());
        assertTrue(result.lines().stream().anyMatch(line -> line.contains("Download: https://github.com/bejiihiu/tuff/releases/tag/v26.3.build.43")));
    }

    @Test
    void anOlderReleaseIsNotAnUpdate() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.41", false));

        assertEquals(UpdateResult.Status.UP_TO_DATE, this.checker(transport, stable(42), FIXED).check().status());
    }

    @Test
    void theSameReleaseIsNotAnUpdate() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.42", false));

        assertEquals(UpdateResult.Status.UP_TO_DATE, this.checker(transport, stable(42), FIXED).check().status());
    }

    @Test
    void aLocalJarWithoutABuildNumberNeverAsksTheNetwork() {
        // what ./gradlew build produces: Build-Number empty, Git-Commit present, version local-SNAPSHOT
        final LocalBuild local = new LocalBuild("26.3", OptionalInt.empty(), Optional.of("26.3.local-SNAPSHOT"), "26.3-DEV-abc1234");
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.43", false));

        final UpdateResult result = this.checker(transport, local, FIXED).check();

        assertEquals(UpdateResult.Status.LOCAL_BUILD, result.status());
        assertEquals(0, transport.requests(), "a local build must not even ask");
        assertFalse(result.lines().stream().anyMatch(line -> line.contains("A newer Tuff build is available")));
    }

    @Test
    void a404MeansNoInformationNeverAnUpdate() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(404, "{\"message\":\"Not Found\"}");

        final UpdateResult result = this.checker(transport, stable(42), FIXED).check();

        assertEquals(UpdateResult.Status.UNKNOWN_REMOTE, result.status());
        assertTrue(result.remoteTag().isEmpty());
        assertFalse(result.lines().stream().anyMatch(line -> line.contains("A newer Tuff build is available")));
        assertTrue(this.warnings.isEmpty(), "a repo without releases is not an error worth a log line");
    }

    @Test
    void a403IsNoInformationAndIsLoggedOnce() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(403, "{\"message\":\"rate limited\"}")
            .then(403, "{\"message\":\"rate limited\"}");
        final TuffUpdateChecker checker = this.checker(transport, stable(42), FIXED);

        assertEquals(UpdateResult.Status.UNKNOWN_REMOTE, checker.check().status());
        assertEquals(UpdateResult.Status.UNKNOWN_REMOTE, checker.check().status());

        assertEquals(2, transport.requests());
        assertEquals(1, this.warnings.size(), "the same failure must not spam the log");
    }

    @Test
    void aTimeoutIsNoInformation() {
        final FakeReleaseTransport transport = FakeReleaseTransport.failing(new SocketTimeoutException("read timed out"));

        final UpdateResult result = this.checker(transport, stable(42), FIXED).check();

        assertEquals(UpdateResult.Status.UNKNOWN_REMOTE, result.status());
        assertEquals(1, this.warnings.size());
        assertTrue(this.warnings.getFirst().contains("Could not reach GitHub"));
    }

    @Test
    void malformedJsonIsNoInformation() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, "{this is not json");

        final UpdateResult result = this.checker(transport, stable(42), FIXED).check();

        assertEquals(UpdateResult.Status.UNKNOWN_REMOTE, result.status());
        assertEquals(1, this.warnings.size());
    }

    @Test
    void aPayloadWithoutAUsableTagIsNoInformation() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("release-notes", false));

        assertEquals(UpdateResult.Status.UNKNOWN_REMOTE, this.checker(transport, stable(42), FIXED).check().status());
    }

    @Test
    void aNewerBetaDoesNotGetPushedAtAStableBuild() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.43-beta", true));

        final UpdateResult result = this.checker(transport, stable(42), FIXED).check();

        assertEquals(UpdateResult.Status.NEWER_PRERELEASE, result.status());
        assertFalse(result.lines().stream().anyMatch(line -> line.contains("A newer Tuff build is available")));
    }

    @Test
    void aPrereleaseTagIsEnoughEvenWhenGitHubDidNotFlagIt() {
        // a release published without ticking "pre-release"; the tag is the stronger signal
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.43-beta", false));

        assertEquals(UpdateResult.Status.NEWER_PRERELEASE, this.checker(transport, stable(42), FIXED).check().status());
    }

    @Test
    void theBetaOfTheSameNumberIsNotAnUpdate() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.42-beta", false));

        assertEquals(UpdateResult.Status.UP_TO_DATE, this.checker(transport, stable(42), FIXED).check().status());
    }

    @Test
    void aBetaPromotedToStableIsAnUpdate() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.42-stable", false));

        assertEquals(UpdateResult.Status.UPDATE_AVAILABLE, this.checker(transport, beta(42), FIXED).check().status());
    }

    @Test
    void aNewerBetaIsAnUpdateForABetaBuild() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.43-beta", true));

        assertEquals(UpdateResult.Status.UPDATE_AVAILABLE, this.checker(transport, beta(42), FIXED).check().status());
    }

    @Test
    void aReleaseForAnotherMinecraftLineIsNoInformation() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.4.build.5", false));

        final UpdateResult result = this.checker(transport, stable(42), FIXED).check();

        assertEquals(UpdateResult.Status.UNKNOWN_REMOTE, result.status());
        assertTrue(result.detail().orElseThrow().contains("26.4"));
    }

    @Test
    void aBuildAheadOfTheLatestReleaseIsUpToDate() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.40", false));

        assertEquals(UpdateResult.Status.UP_TO_DATE, this.checker(transport, stable(42), FIXED).check().status());
    }

    @Test
    void disabledNeverCallsTheNetwork() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.43", false));

        final UpdateResult result = this.checker(transport, stable(42), FIXED, true).check();

        assertEquals(UpdateResult.Status.DISABLED, result.status());
        assertEquals(0, transport.requests());
    }

    @Test
    void theRequestTargetsTheTuffReleasesEndpointWithABound() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.43", false));

        this.checker(transport, stable(42), FIXED).check();

        assertEquals(TuffUpdateChecker.LATEST_RELEASE, transport.lastUri());
        assertNotNull(transport.lastTimeout());
        assertTrue(transport.lastTimeout().toSeconds() > 0 && transport.lastTimeout().toSeconds() <= 30);
    }

    @Test
    void aSuccessIsCached() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.43", false));
        final TuffUpdateChecker checker = this.checker(transport, stable(42), FIXED);

        checker.check();
        checker.check();

        assertEquals(1, transport.requests());
    }

    @Test
    void theCacheExpires() {
        final FakeReleaseTransport transport = FakeReleaseTransport.answering(200, release("v26.3.build.43", false))
            .then(200, release("v26.3.build.43", false));
        final MutableClock clock = new MutableClock(FIXED.instant());
        final TuffUpdateChecker checker = this.checker(transport, stable(42), clock);

        checker.check();
        clock.advance(SUCCESS_TTL.plusSeconds(1));
        checker.check();

        assertEquals(2, transport.requests());
    }

    private TuffUpdateChecker checker(final FakeReleaseTransport transport, final LocalBuild local, final Clock clock) {
        return this.checker(transport, local, clock, false);
    }

    private TuffUpdateChecker checker(final FakeReleaseTransport transport, final LocalBuild local, final Clock clock, final boolean disabled) {
        return new TuffUpdateChecker(
            transport,
            TuffUpdateChecker.LATEST_RELEASE,
            () -> local,
            () -> disabled,
            clock,
            Duration.ofSeconds(5),
            SUCCESS_TTL,
            FAILURE_TTL,
            this.warnings::add
        );
    }

    private static LocalBuild stable(final int build) {
        return new LocalBuild("26.3", OptionalInt.of(build), Optional.of("26.3.build." + build + "-stable"), "26.3-" + build + "-abc1234");
    }

    private static LocalBuild beta(final int build) {
        return new LocalBuild("26.3", OptionalInt.of(build), Optional.of("26.3.build." + build + "-beta"), "26.3-" + build + "-abc1234");
    }

    private static String release(final String tag, final boolean prerelease) {
        return """
            {"tag_name":"%s","prerelease":%s,"html_url":"https://github.com/bejiihiu/tuff/releases/tag/%s"}
            """.formatted(tag, prerelease, tag);
    }
}
