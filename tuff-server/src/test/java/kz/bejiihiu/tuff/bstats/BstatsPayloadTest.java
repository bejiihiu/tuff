package kz.bejiihiu.tuff.bstats;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a submission says about this server: the id selects the page, the rest is Tuff - not the
 * server it was forked from.
 */
class BstatsPayloadTest {

    private static final BstatsPayload.Profile PROFILE = new BstatsPayload.Profile(
        "26.3.build.42",
        "1.21.9",
        "Tuff version 26.3.build.42 (MC: 1.21.9)",
        "Tuff",
        "25",
        "Linux",
        "amd64",
        "6.8.0",
        16
    );

    @Test
    void theServiceIdAndTheTuffNameTravelWithEverySubmission() {
        final JsonObject json = parse();

        assertEquals(19904, json.getAsJsonObject("service").get("id").getAsInt());
        assertEquals("Tuff", json.get("bukkitName").getAsString());
        assertEquals("26.3.build.42", json.getAsJsonObject("service").get("pluginVersion").getAsString());
        assertEquals("Tuff version 26.3.build.42 (MC: 1.21.9)", json.get("bukkitVersion").getAsString());
        assertEquals(3, json.get("playerAmount").getAsInt());
        assertEquals(1, json.get("onlineMode").getAsInt());
        assertEquals("8b7b1c8e-6d8a-4d33-9c29-3f2b3b6e1d5a", json.get("serverUUID").getAsString());
        assertEquals("Tuff/1", json.get("metricsVersion").getAsString());
    }

    @Test
    void theChartsDescribeTheTuffBuildAndTheMachine() {
        final List<String> chartIds = new ArrayList<>();
        for (final JsonElement chart : parse().getAsJsonObject("service").getAsJsonArray("customCharts")) {
            chartIds.add(chart.getAsJsonObject().get("chartId").getAsString());
        }

        assertTrue(chartIds.contains("minecraft_version"));
        assertTrue(chartIds.contains("tuff_version"), "the version chart must be Tuff's, not another server's");
        assertTrue(chartIds.contains("players"));
        assertTrue(chartIds.contains("online_mode"));
        assertTrue(chartIds.contains("java_version"));
    }

    @Test
    void theVersionChartCarriesTheBuildNumber() {
        final JsonArray charts = parse().getAsJsonObject("service").getAsJsonArray("customCharts");
        for (final JsonElement chart : charts) {
            final JsonObject object = chart.getAsJsonObject();
            if ("tuff_version".equals(object.get("chartId").getAsString())) {
                assertEquals("26.3.build.42", object.getAsJsonObject("data").get("value").getAsString());
                return;
            }
        }
        throw new AssertionError("no tuff_version chart in the payload");
    }

    private static JsonObject parse() {
        return JsonParser.parseString(
            BstatsPayload.toJson(PROFILE, 19904, "8b7b1c8e-6d8a-4d33-9c29-3f2b3b6e1d5a", 3, true)
        ).getAsJsonObject();
    }
}
