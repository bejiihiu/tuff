package kz.bejiihiu.tuff.update;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.jspecify.annotations.NullMarked;

/**
 * The outcome of one update check, already worded for humans. The same lines feed the startup log
 * and {@code /version}; the command gets the clickable variant.
 *
 * @param status       what the check concluded
 * @param localVersion how the running build identifies itself
 * @param remoteTag    the release tag GitHub returned, when there was one
 * @param remoteUrl    the release page, when there was one
 * @param detail       an extra sentence for the "no information" cases
 */
@NullMarked
record UpdateResult(Status status, String localVersion, Optional<String> remoteTag, Optional<String> remoteUrl, Optional<String> detail) {

    enum Status {
        /** The operator turned the network call off. */
        DISABLED,
        /** A local jar without a build number: nothing to order, nothing to claim. */
        LOCAL_BUILD,
        /** No usable release information: 404, 403, timeout, garbage, another Minecraft line. */
        UNKNOWN_REMOTE,
        /** This build is at least as new as the newest release. */
        UP_TO_DATE,
        /** A newer build exists, but only on a pre-release channel. */
        NEWER_PRERELEASE,
        /** A newer final build exists. */
        UPDATE_AVAILABLE
    }

    /**
     * The message as plain lines, for the log.
     *
     * @return one entry per log line
     */
    List<String> lines() {
        final List<String> lines = new ArrayList<>(4);
        switch (this.status) {
            case DISABLED -> lines.add("Tuff update checks are disabled (" + TuffUpdateCheck.DISABLE_PROPERTY + ")");
            case LOCAL_BUILD -> lines.add("Running a locally built Tuff (" + this.localVersion + "); there is no build number to compare");
            case UNKNOWN_REMOTE -> lines.add("No Tuff update information right now (you are on " + this.localVersion + ")");
            case UP_TO_DATE -> lines.add("You are running the latest Tuff build (" + this.localVersion + ")");
            case NEWER_PRERELEASE -> {
                lines.add("A newer Tuff pre-release exists: " + this.remoteTag.orElse("unknown"));
                lines.add("You are on " + this.localVersion + "; pre-releases are not suggested to stable builds");
            }
            case UPDATE_AVAILABLE -> {
                lines.add("*************************************************************************************");
                lines.add("A newer Tuff build is available: " + this.remoteTag.orElse("unknown"));
                lines.add("You are running " + this.localVersion);
                lines.add("Download: " + this.remoteUrl.orElse(TuffUpdateCheck.RELEASES_PAGE));
                lines.add("*************************************************************************************");
            }
        }
        this.detail.ifPresent(lines::add);
        return List.copyOf(lines);
    }

    /**
     * The same message as a component. Only the update case carries a clickable download link.
     *
     * @return the message for the command sender
     */
    Component component() {
        final NamedTextColor color = switch (this.status) {
            case UP_TO_DATE -> NamedTextColor.GREEN;
            case DISABLED, LOCAL_BUILD -> NamedTextColor.GRAY;
            case UNKNOWN_REMOTE, NEWER_PRERELEASE -> NamedTextColor.YELLOW;
            case UPDATE_AVAILABLE -> NamedTextColor.GOLD;
        };
        final String url = this.remoteUrl.orElse(TuffUpdateCheck.RELEASES_PAGE);
        Component message = Component.empty();
        boolean first = true;
        for (final String line : this.lines()) {
            if (!first) {
                message = message.append(Component.newline());
            }
            first = false;
            if (this.status == Status.UPDATE_AVAILABLE && line.startsWith("Download: ")) {
                message = message.append(Component.text("Download: ", NamedTextColor.GRAY)
                    .append(Component.text(url, NamedTextColor.GOLD)
                        .hoverEvent(Component.text("Click to open", NamedTextColor.WHITE))
                        .clickEvent(ClickEvent.openUrl(url))));
            } else {
                message = message.append(Component.text(line, color));
            }
        }
        return message;
    }
}
