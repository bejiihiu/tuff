package kz.bejiihiu.tuff.update;

import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.util.JarManifests;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.jar.Manifest;
import org.jspecify.annotations.NullMarked;

/**
 * What this server is running, as far as versioning goes: the Minecraft line, the build number and
 * the gradle version string that carries the channel.
 *
 * <p>The version string comes from {@code Specification-Version} in the jar manifest, which the tuff
 * build writes from {@code project.version}: {@code 26.3.build.42-stable} for a CI build,
 * {@code 26.3.local-SNAPSHOT} for anything built without {@code BUILD_NUMBER}.
 *
 * @param minecraftVersion     the Minecraft line this build targets
 * @param buildNumber          the CI build number, empty for a local build
 * @param specificationVersion the gradle version string carrying the channel
 * @param label                the short label the manifest reports
 */
@NullMarked
record LocalBuild(String minecraftVersion, OptionalInt buildNumber, Optional<String> specificationVersion, String label) {

    private static final String SPECIFICATION_VERSION = "Specification-Version";

    /**
     * Reads the running build. Called on the async updater thread, never at class-init time.
     *
     * @return the build this server was started from
     */
    static LocalBuild detect() {
        final ServerBuildInfo info = ServerBuildInfo.buildInfo();
        final Manifest manifest = JarManifests.manifest(TuffVersionFetcher.class);
        final String specificationVersion = manifest == null ? null : manifest.getMainAttributes().getValue(SPECIFICATION_VERSION);
        return new LocalBuild(
            info.minecraftVersionId(),
            info.buildNumber(),
            specificationVersion == null || specificationVersion.isBlank() ? Optional.empty() : Optional.of(specificationVersion.trim()),
            info.asString(ServerBuildInfo.StringRepresentation.VERSION_SIMPLE)
        );
    }

    /**
     * The local build as an orderable version. Empty when there is nothing to order against: no
     * {@code Build-Number} and a {@code local-SNAPSHOT} version string. That is the normal state of
     * a jar someone built themselves, and no update may ever be claimed for it.
     *
     * @return the local version, or empty when the build cannot be placed on the release line
     */
    Optional<TuffVersion> ordered() {
        if (this.specificationVersion.isPresent()) {
            final Optional<TuffVersion> parsed = TuffVersion.parse(this.specificationVersion.get());
            if (parsed.isPresent()) {
                return parsed;
            }
        }
        if (this.buildNumber.isPresent()) {
            // older jars may not carry Specification-Version; the build number alone still orders us,
            // we just do not know the channel and say so with an empty one
            return Optional.of(new TuffVersion(this.minecraftVersion, this.buildNumber.getAsInt(), Optional.empty()));
        }
        return Optional.empty();
    }
}
