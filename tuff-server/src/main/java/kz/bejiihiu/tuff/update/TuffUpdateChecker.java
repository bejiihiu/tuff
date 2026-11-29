package kz.bejiihiu.tuff.update;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Asks GitHub for the newest Tuff release and decides whether this build is behind.
 *
 * <p>The rules that keep it honest:
 * <ul>
 *   <li>a local build without a build number is never compared to anything;</li>
 *   <li>404 (no releases published yet) and 403 (rate limit) mean "no information", never "behind";</li>
 *   <li>a newer build on a pre-release channel is reported as such, it is not pushed at stable builds;</li>
 *   <li>one broken request is logged once and then swallowed, and the answer is cached.</li>
 * </ul>
 *
 * <p>Every decision is made by {@link #check()}, which does at most one bounded network round trip
 * per cache window.
 */
@NullMarked
final class TuffUpdateChecker {

    static final URI LATEST_RELEASE = URI.create("https://api.github.com/repos/bejiihiu/tuff/releases/latest");

    private static final Logger LOGGER = LogManager.getLogger("Tuff/Update");
    private static final String USER_AGENT = "Tuff update checker (https://github.com/bejiihiu/tuff)";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration SUCCESS_TTL = Duration.ofMinutes(10);
    private static final Duration FAILURE_TTL = Duration.ofMinutes(1);

    private final ReleaseTransport transport;
    private final URI endpoint;
    private final Supplier<LocalBuild> localBuild;
    private final BooleanSupplier disabled;
    private final Clock clock;
    private final Duration timeout;
    private final Duration successTtl;
    private final Duration failureTtl;
    private final Consumer<String> warnings;
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    private @Nullable Cached cached;

    TuffUpdateChecker(
        final ReleaseTransport transport,
        final URI endpoint,
        final Supplier<LocalBuild> localBuild,
        final BooleanSupplier disabled,
        final Clock clock,
        final Duration timeout,
        final Duration successTtl,
        final Duration failureTtl,
        final Consumer<String> warnings
    ) {
        this.transport = transport;
        this.endpoint = endpoint;
        this.localBuild = localBuild;
        this.disabled = disabled;
        this.clock = clock;
        this.timeout = timeout;
        this.successTtl = successTtl;
        this.failureTtl = failureTtl;
        this.warnings = warnings;
    }

    static TuffUpdateChecker createDefault() {
        return new TuffUpdateChecker(
            new JdkReleaseTransport(CONNECT_TIMEOUT, USER_AGENT),
            LATEST_RELEASE,
            LocalBuild::detect,
            TuffUpdateCheck::disabled,
            Clock.systemUTC(),
            REQUEST_TIMEOUT,
            SUCCESS_TTL,
            FAILURE_TTL,
            LOGGER::warn
        );
    }

    /**
     * Runs the check. Never throws for network or payload problems; they come back as
     * {@link UpdateResult.Status#UNKNOWN_REMOTE}.
     *
     * @return the conclusion and the words for it
     */
    UpdateResult check() {
        final LocalBuild local = this.localBuild.get();
        if (this.disabled.getAsBoolean()) {
            return new UpdateResult(UpdateResult.Status.DISABLED, local.label(), Optional.empty(), Optional.empty(), Optional.empty());
        }
        final Optional<TuffVersion> localVersion = local.ordered();
        if (localVersion.isEmpty()) {
            // built by hand: no Build-Number, a local-SNAPSHOT version. nothing to order, no claim.
            return new UpdateResult(UpdateResult.Status.LOCAL_BUILD, local.label(), Optional.empty(), Optional.empty(), Optional.empty());
        }
        final Optional<RemoteRelease> latest = this.latestRelease();
        if (latest.isEmpty()) {
            return new UpdateResult(UpdateResult.Status.UNKNOWN_REMOTE, local.label(), Optional.empty(), Optional.empty(), Optional.empty());
        }
        final RemoteRelease release = latest.get();
        if (!release.version().minecraftVersion().equals(localVersion.get().minecraftVersion())) {
            return new UpdateResult(
                UpdateResult.Status.UNKNOWN_REMOTE,
                local.label(),
                Optional.of(release.tag()),
                Optional.of(release.pageUrl()),
                Optional.of("The newest Tuff release is for Minecraft " + release.version().minecraftVersion())
            );
        }
        if (release.version().compareOrder(localVersion.get()) <= 0) {
            return new UpdateResult(UpdateResult.Status.UP_TO_DATE, local.label(), Optional.of(release.tag()), Optional.of(release.pageUrl()), Optional.empty());
        }
        if (release.isPrerelease() && !localVersion.get().isPrerelease()) {
            return new UpdateResult(UpdateResult.Status.NEWER_PRERELEASE, local.label(), Optional.of(release.tag()), Optional.of(release.pageUrl()), Optional.empty());
        }
        return new UpdateResult(UpdateResult.Status.UPDATE_AVAILABLE, local.label(), Optional.of(release.tag()), Optional.of(release.pageUrl()), Optional.empty());
    }

    /**
     * One cached lookup. Synchronized on purpose: the startup check and a concurrent {@code /version}
     * must not race two identical requests, and holding the lock while the request runs is fine
     * because both callers are off the tick threads.
     *
     * @return the newest release, or empty when there is no usable information
     */
    private synchronized Optional<RemoteRelease> latestRelease() {
        final Instant now = this.clock.instant();
        final Cached current = this.cached;
        if (current != null && now.isBefore(current.expiresAt())) {
            return current.release();
        }
        final Optional<RemoteRelease> release = this.fetch();
        this.cached = new Cached(release, now.plus(release.isPresent() ? this.successTtl : this.failureTtl));
        return release;
    }

    private Optional<RemoteRelease> fetch() {
        try {
            final ReleaseTransport.Response response = this.transport.get(this.endpoint, this.timeout);
            if (response.status() == HttpURLConnection.HTTP_NOT_FOUND) {
                // the repo exists but has no final release yet (or the repo went away). that is "no
                // information", definitely not "you are behind".
                return Optional.empty();
            }
            if (response.status() != HttpURLConnection.HTTP_OK) {
                this.warnOnce("http-" + response.status(),
                    "The Tuff update check got HTTP " + response.status() + "; no update information");
                return Optional.empty();
            }
            return Optional.of(parse(response.body()));
        } catch (final IOException ex) {
            this.warnOnce(ex.getClass().getName(), "Could not reach GitHub for the Tuff update check: " + ex.getMessage());
            return Optional.empty();
        } catch (final RuntimeException ex) {
            this.warnOnce("payload", "Could not read the Tuff release response from GitHub: " + ex.getMessage());
            return Optional.empty();
        }
    }

    private static RemoteRelease parse(final String body) {
        final JsonElement root = JsonParser.parseString(body);
        if (!root.isJsonObject()) {
            throw new IllegalStateException("the release payload is not a json object");
        }
        final JsonObject json = root.getAsJsonObject();
        final String tag = requiredString(json, "tag_name");
        final TuffVersion version = TuffVersion.parse(tag)
            .orElseThrow(() -> new IllegalStateException("release tag '" + tag + "' is not a Tuff build tag"));
        final boolean prerelease = json.has("prerelease") && json.get("prerelease").getAsBoolean();
        final String page = json.has("html_url") && !json.get("html_url").isJsonNull()
            ? json.get("html_url").getAsString()
            : TuffUpdateCheck.RELEASES_PAGE;
        return new RemoteRelease(tag, version, prerelease, page);
    }

    private static String requiredString(final JsonObject json, final String member) {
        if (!json.has(member) || json.get(member).isJsonNull() || json.get(member).getAsString().isBlank()) {
            throw new IllegalStateException("the release payload has no usable '" + member + "'");
        }
        return json.get(member).getAsString();
    }

    private void warnOnce(final String key, final String message) {
        if (this.warned.add(key)) {
            this.warnings.accept(message);
        }
    }

    private record Cached(Optional<RemoteRelease> release, Instant expiresAt) {
    }
}
