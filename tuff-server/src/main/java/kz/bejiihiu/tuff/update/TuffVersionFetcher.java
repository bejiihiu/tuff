package kz.bejiihiu.tuff.update;

import com.destroystokyo.paper.util.VersionFetcher;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.jspecify.annotations.NullMarked;

import static net.kyori.adventure.text.Component.text;

/**
 * Update checker for Tuff, shown by {@code /version} and by the startup line.
 *
 * <p>Releases live on GitHub, so the newest tag of {@code bejiihiu/tuff} is compared with this build.
 * PaperMC's fill/jenkins APIs are not used at all. The comparison itself lives in
 * {@link TuffUpdateChecker}; this class is only the {@link VersionFetcher} face of it.
 */
@NullMarked
public final class TuffVersionFetcher implements VersionFetcher {

    @Override
    public long getCacheTime() {
        return 600_000L; // ten minutes; the checker caches for the same window
    }

    @Override
    public Component getVersionMessage() {
        try {
            return TuffUpdateCheck.checker().check().component();
        } catch (RuntimeException _) {
            // /version must never fail because the update check did
            return text("Could not check for Tuff updates", NamedTextColor.YELLOW);
        }
    }
}
