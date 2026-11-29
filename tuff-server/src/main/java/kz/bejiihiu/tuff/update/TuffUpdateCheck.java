package kz.bejiihiu.tuff.update;

import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.NullMarked;

/**
 * The one place update information comes from: the startup log line, the {@code /version} command and
 * the operator opt-out all go through here.
 *
 * <p>The network call is opt-out on purpose - it is egress, not a feature. Start the server with
 * {@code -Dtuff.disableVersionCheck=true} and Tuff never talks to GitHub. Upstream's own
 * {@code paper.disableStartupVersionCheck} property and the {@code update-checker.enabled} setting
 * still gate the startup line as before, but they do not silence {@code /version}; this switch does.
 */
@NullMarked
public final class TuffUpdateCheck {

    /** When set to {@code true}, no Tuff update request is ever made. */
    public static final String DISABLE_PROPERTY = "tuff.disableVersionCheck";

    static final String RELEASES_PAGE = "https://github.com/bejiihiu/tuff/releases/latest";

    private static final Logger LOGGER = LogManager.getLogger("Tuff/Update");

    private TuffUpdateCheck() {
    }

    private static final class Holder {
        private static final TuffUpdateChecker INSTANCE = TuffUpdateChecker.createDefault();
    }

    static TuffUpdateChecker checker() {
        return Holder.INSTANCE;
    }

    static boolean disabled() {
        return Boolean.getBoolean(DISABLE_PROPERTY);
    }

    /**
     * Logs the update state once, at startup. Called from the server's async executor, so the boot
     * sequence never waits on GitHub; every wait inside is bounded and every failure is swallowed
     * after one log line.
     */
    public static void logStartupMessage() {
        try {
            final UpdateResult result = checker().check();
            final List<String> lines = result.lines();
            if (result.status() == UpdateResult.Status.UPDATE_AVAILABLE) {
                lines.forEach(LOGGER::warn);
            } else {
                lines.forEach(LOGGER::info);
            }
        } catch (final RuntimeException ex) {
            // a broken update check is not a reason to fail a boot
            LOGGER.warn("The Tuff update check failed; the server keeps running", ex);
        }
    }
}
