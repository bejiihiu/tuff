package kz.bejiihiu.tuff.update;

import org.jspecify.annotations.NullMarked;

/**
 * The newest release GitHub told us about.
 *
 * @param tag        the release tag, verbatim
 * @param version    the parsed tag
 * @param prerelease the {@code prerelease} flag from the api
 * @param pageUrl    the release page, for the clickable link
 */
@NullMarked
record RemoteRelease(String tag, TuffVersion version, boolean prerelease, String pageUrl) {

    /**
     * The release is a pre-release either because GitHub says so or because the tag carries a
     * non-final channel. A tag is the stronger signal: a release published without ticking the
     * "pre-release" box must still not be pushed at stable operators.
     *
     * @return true when this release is not a final build
     */
    boolean isPrerelease() {
        return this.prerelease || this.version.isPrerelease();
    }
}
