package kz.bejiihiu.tuff.update;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * A Tuff build version, parsed from a release tag or from the version string in our own manifest.
 *
 * <p>Both spellings exist in the wild: git tags look like {@code v26.3.build.42} (the release
 * workflow only ever tags that shape), while the gradle project version carries the channel, e.g.
 * {@code 26.3.build.42-stable}. Parsing accepts either, strips the leading {@code v} and lowercases
 * the channel.
 *
 * <p>A version only exists when the string really contains {@code .build.<number>}. Anything else -
 * {@code 26.3.local-SNAPSHOT}, a branch name, a tag like {@code release-notes} - is not a version we
 * can order, so callers must treat it as "no information" instead of guessing a build number.
 *
 * @param minecraftVersion the Minecraft line the build targets
 * @param buildNumber      the build number
 * @param channel          the release channel, empty when the tag has no suffix
 */
@NullMarked
public record TuffVersion(String minecraftVersion, int buildNumber, Optional<String> channel) {

    private static final Pattern BUILD_TAG = Pattern.compile("^(\\d\\S*?)\\.build\\.(\\d+)(?:-([A-Za-z][A-Za-z0-9._-]*))?$");
    private static final Pattern LEADING_V = Pattern.compile("^[vV](?=\\d)");

    private static final int RANK_UNKNOWN = 0;
    private static final int RANK_PRERELEASE = 1;
    private static final int RANK_STABLE = 2;

    /**
     * Parses a tag or version string, returning empty when it is not an orderable Tuff build.
     *
     * @param raw the tag or version string
     * @return the parsed version, or empty when the string carries no build number
     */
    public static Optional<TuffVersion> parse(final String raw) {
        final String normalized = LEADING_V.matcher(raw.trim()).replaceFirst("");
        final Matcher matcher = BUILD_TAG.matcher(normalized);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        final int buildNumber;
        try {
            buildNumber = Integer.parseInt(matcher.group(2));
        } catch (NumberFormatException _) {
            // a build number that does not fit in an int is not a build we can compare against
            return Optional.empty();
        }
        return Optional.of(new TuffVersion(matcher.group(1), buildNumber, normalizeChannel(matcher.group(3))));
    }

    private static Optional<String> normalizeChannel(final @Nullable String channel) {
        return channel == null ? Optional.empty() : Optional.of(channel.toLowerCase(Locale.ROOT));
    }

    /**
     * Orders two builds of the same Minecraft version: build number first, then the channel, so a
     * stable build outranks the beta of the same number.
     *
     * @param other the other version
     * @return negative when this build is older, zero when it is the same, positive when it is newer
     */
    public int compareOrder(final TuffVersion other) {
        final int byBuildNumber = Integer.compare(this.buildNumber, other.buildNumber);
        return byBuildNumber != 0 ? byBuildNumber : Integer.compare(this.channelRank(), other.channelRank());
    }

    /**
     * Whether this build came from a pre-release channel ({@code beta}, {@code rc}, {@code pre},
     * anything that is not a final channel). An unknown channel is not a pre-release.
     *
     * @return true when the channel means "not a stable build"
     */
    public boolean isPrerelease() {
        return this.channelRank() == RANK_PRERELEASE;
    }

    private int channelRank() {
        if (this.channel.isEmpty()) {
            return RANK_UNKNOWN;
        }
        return switch (this.channel.get()) {
            case "stable", "release", "final" -> RANK_STABLE;
            default -> RANK_PRERELEASE;
        };
    }
}
