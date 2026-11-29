package kz.bejiihiu.tuff.bstats;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jspecify.annotations.NullMarked;

/**
 * The body of a bStats submission, in the documented v2 data format.
 *
 * <p>The destination is chosen by {@code service.id}: that is the number an operator copies from
 * bStats into {@code bstats.plugin-id}. Everything else describes the server - the Tuff build it
 * runs, the Minecraft line, the Java version and how many players are online. No player names, no
 * addresses, no world data.
 *
 * <p>Charts are the same shapes the bStats backend has always accepted for these ids; the version
 * chart is Tuff's own, so nothing here is borrowed from another server's page.
 */
@NullMarked
final class BstatsPayload {

    /**
     * Marks the payload as Tuff's, so the backend can tell it from the stock sender.
     */
    static final String METRICS_VERSION = "Tuff/1";

    private static final Gson GSON = new Gson();

    private BstatsPayload() {
    }

    /**
     * Builds the json body of one submission.
     *
     * @param profile    the build and machine this server runs on
     * @param serviceId  the bStats service id from {@code config/tuff.yml}
     * @param serverUuid the anonymous server uuid
     * @param players    players online right now
     * @param onlineMode whether the server authenticates against Mojang
     * @return the json body as a string
     */
    static String toJson(final Profile profile, final int serviceId, final String serverUuid,
                         final int players, final boolean onlineMode) {
        final JsonObject root = new JsonObject();
        root.addProperty("playerAmount", players);
        root.addProperty("onlineMode", onlineMode ? 1 : 0);
        root.addProperty("bukkitVersion", profile.bukkitVersion());
        root.addProperty("bukkitName", profile.bukkitName());
        root.addProperty("javaVersion", profile.javaVersion());
        root.addProperty("osName", profile.osName());
        root.addProperty("osArch", profile.osArch());
        root.addProperty("osVersion", profile.osVersion());
        root.addProperty("coreCount", profile.coreCount());

        final JsonArray charts = new JsonArray();
        charts.add(pie("minecraft_version", profile.minecraftVersion()));
        charts.add(pie("tuff_version", profile.serviceVersion()));
        charts.add(pie("online_mode", onlineMode ? "online" : "offline"));
        charts.add(pie("java_version", profile.javaVersion()));
        charts.add(line("players", players));

        final JsonObject service = new JsonObject();
        service.addProperty("pluginVersion", profile.serviceVersion());
        service.addProperty("id", serviceId);
        service.add("customCharts", charts);

        root.add("service", service);
        root.addProperty("serverUUID", serverUuid);
        root.addProperty("metricsVersion", METRICS_VERSION);
        return GSON.toJson(root);
    }

    private static JsonObject pie(final String chartId, final String value) {
        final JsonObject chart = new JsonObject();
        chart.addProperty("chartId", chartId);
        final JsonObject data = new JsonObject();
        data.addProperty("value", value);
        chart.add("data", data);
        return chart;
    }

    private static JsonObject line(final String chartId, final int value) {
        final JsonObject chart = new JsonObject();
        chart.addProperty("chartId", chartId);
        final JsonObject data = new JsonObject();
        data.addProperty("value", value);
        chart.add("data", data);
        return chart;
    }

    /**
     * What this server is, independent of the operator's consent: the Tuff build, the Minecraft
     * line it targets and the machine it runs on.
     *
     * @param serviceVersion   the Tuff build, as the manifest reports it
     * @param minecraftVersion the Minecraft version id
     * @param bukkitVersion    the full server version string
     * @param bukkitName       the server brand, {@code Tuff} for this build
     * @param javaVersion      the runtime version
     * @param osName           the operating system
     * @param osArch           the processor architecture
     * @param osVersion        the operating system version
     * @param coreCount        processors the JVM sees
     */
    record Profile(
        String serviceVersion,
        String minecraftVersion,
        String bukkitVersion,
        String bukkitName,
        String javaVersion,
        String osName,
        String osArch,
        String osVersion,
        int coreCount
    ) {
    }
}
