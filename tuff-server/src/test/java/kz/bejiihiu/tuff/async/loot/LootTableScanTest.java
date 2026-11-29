package kz.bejiihiu.tuff.async.loot;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.util.Set;
import java.util.TreeSet;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.level.storage.loot.LootTable;
import org.bukkit.support.environment.AllFeatures;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The perimeter: which tables may leave the region, and why the ones that may not are refused.
 *
 * <p>Every case here is a refusal, because a refusal is what keeps a worker away from the world. The
 * tables are real {@code LootTable} objects parsed by the production codec from the same json shape the
 * vanilla data pack uses ({@code modifier} holds functions, {@code condition} holds one condition), so a
 * case that should be refused by a name and one that should be refused by a reference are both exercised
 * the way a data pack would exercise them.
 */
@AllFeatures
@Timeout(120)
class LootTableScanTest {

    @Test
    void everyRegisteredConstructIsClassified() {
        final Set<String> unclassified = new TreeSet<>(LootTableScan.registeredTypes());
        unclassified.removeAll(LootTableScan.pureTypes());
        unclassified.removeAll(LootTableScan.impureTypes());
        assertEquals(Set.of(), unclassified,
            "a construct registered by this version is neither allowed nor denied; decide which it is");

        final Set<String> both = new TreeSet<>(LootTableScan.pureTypes());
        both.retainAll(LootTableScan.impureTypes());
        assertEquals(Set.of(), both, "a construct cannot be both allowed and denied");

        final Set<String> phantom = new TreeSet<>(LootTableScan.pureTypes());
        phantom.addAll(LootTableScan.impureTypes());
        phantom.removeAll(LootTableScan.registeredTypes());
        assertEquals(Set.of(), phantom, "a listed construct is not registered by this version");
        assertTrue(LootTableScan.registeredTypes().size() > 50, "the type registries must be populated");
    }

    @Test
    void aReferenceInAConditionPositionGoesInline() {
        // the exact shape a data pack splits a table into: a bare id where an inline condition could sit
        final LootTable table = table("""
            {"type": "minecraft:chest",
             "pools": [{"rolls": 1,
               "condition": {"type": "minecraft:inverted", "term": "minecraft:block/fast_cooking"},
               "entries": [{"type": "minecraft:item", "name": "minecraft:stone"}]}]}
            """);
        assertEquals(LootUnpackMetrics.Reason.CONTEXT, refusal(table),
            "a condition reference hides its content from the scan, so the table cannot leave the region");
    }

    @Test
    void aReferenceInAProviderPositionGoesInline() {
        final LootTable table = table("""
            {"type": "minecraft:chest",
             "pools": [{"rolls": "minecraft:compostable/low",
               "entries": [{"type": "minecraft:item", "name": "minecraft:stone"}]}]}
            """);
        assertEquals(LootUnpackMetrics.Reason.CONTEXT, refusal(table),
            "a number provider reference is a bare id the table's json does not describe");
    }

    @Test
    void aReferenceThatDoesNotExistCannotEvenBeParsed() {
        // this is why the refusal has to be key driven and not resolution driven: the codec already
        // resolves every reference at load, so a table that reaches the scan always points at a real
        // element, and "it resolves" can never mean "its content was checked"
        assertThrows(IllegalStateException.class, () -> table("""
            {"type": "minecraft:chest", "modifier": "test:custom",
             "pools": [{"rolls": 1, "entries": [{"type": "minecraft:item", "name": "minecraft:stone"}]}]}
            """), "an unresolvable modifier must be rejected by the production codec");
    }

    @Test
    void theCommandStorageProviderGoesInline() {
        final LootTable table = table("""
            {"type": "minecraft:chest",
             "pools": [{"rolls": {"type": "minecraft:storage", "storage": "test:box", "path": "count"},
               "entries": [{"type": "minecraft:item", "name": "minecraft:stone"}]}]}
            """);
        assertEquals(LootUnpackMetrics.Reason.CONTEXT, refusal(table),
            "the command storage provider writes a map and can read from disk, so it stays on the region");
        assertTrue(LootTableScan.impureTypes().contains("minecraft:storage"),
            "the deny list must name it explicitly, not rely on an omission");
    }

    @Test
    void theEnvironmentAttributeProviderGoesInline() {
        final LootTable table = table("""
            {"type": "minecraft:chest",
             "pools": [{"rolls": 1, "entries": [{"type": "minecraft:item", "name": "minecraft:leather_helmet",
               "modifier": [{"type": "minecraft:set_damage",
                 "damage": {"type": "minecraft:environment_attribute",
                   "attribute": "minecraft:gameplay/sky_light_level"}}]}]}]}
            """);
        assertEquals(LootUnpackMetrics.Reason.CONTEXT, refusal(table),
            "the environment attribute provider reads clocks and biomes and shares the sampler caches");
        assertTrue(LootTableScan.impureTypes().contains("minecraft:environment_attribute"),
            "the deny list must name it explicitly");
    }

    @Test
    void aTableThatCopiesPlayerComponentsGoesInline() {
        final LootTable table = table("""
            {"type": "minecraft:chest",
             "pools": [{"rolls": 1, "entries": [{"type": "minecraft:item", "name": "minecraft:leather_helmet",
               "modifier": [{"type": "minecraft:copy_components", "source": "this"}]}]}]}
            """);
        assertEquals(LootUnpackMetrics.Reason.CONTEXT, refusal(table),
            "components copied from the opener read THIS_ENTITY, which the worker never has");
    }

    @Test
    void aTableThatReadsABlockGoesInline() {
        final LootTable table = table("""
            {"type": "minecraft:chest",
             "pools": [{"rolls": 1,
               "condition": {"type": "minecraft:location_check",
                 "predicate": {"block": {"blocks": "minecraft:chest"}}},
               "entries": [{"type": "minecraft:item", "name": "minecraft:stone"}]}]}
            """);
        assertEquals(LootUnpackMetrics.Reason.CONTEXT, refusal(table),
            "a block state lookup is world access");
    }

    @Test
    void aPureTableStillRollsOnAWorker() {
        final LootTable table = table("""
            {"type": "minecraft:chest",
             "pools": [{"rolls": 1, "bonus_rolls": 0,
               "condition": {"type": "minecraft:inverted",
                 "term": {"type": "minecraft:random_chance", "chance": 0.25}},
               "entries": [{"type": "minecraft:item", "name": "minecraft:stone",
                 "modifier": [{"type": "minecraft:set_count",
                   "count": {"type": "minecraft:uniform", "min": 1, "max": 3}},
                   {"type": "minecraft:set_name", "name": {"text": "a stone"}, "target": "item_name"},
                   {"type": "minecraft:enchant_randomly"}]}]}]}
            """);
        assertNull(refusal(table), "a table of allowed constructs must keep its offload");
    }

    /**
     * Parses a table with the production codec and the loaded data pack.
     *
     * @param json loot table json
     * @return the table
     */
    private static LootTable table(final String json) {
        final RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, lookup());
        return LootTable.DIRECT_CODEC.parse(ops, JsonParser.parseString(json)).getOrThrow();
    }

    /**
     * Runs the scan the way the region runs it.
     *
     * @param table table to check
     * @return why it cannot leave the region, or {@code null}
     */
    private static LootUnpackMetrics.@Nullable Reason refusal(final LootTable table) {
        assertNotNull(table, "the codec must have parsed the table");
        return LootTableScan.refusal(table, lookup());
    }

    private static HolderLookup.Provider lookup() {
        return LootFixture.loot().lookup();
    }

    /**
     * Guards the allow list itself: a name in it that is not a construct would be a typo that hides a
     * hole, and the two names the audit found missing must stay out of it.
     */
    @Test
    void theAllowListNamesRealConstructs() {
        for (final String pure : LootTableScan.pureTypes()) {
            assertTrue(LootTableScan.registeredTypes().contains(pure), pure + " is not a registered construct");
        }
        assertFalse(LootTableScan.pureTypes().contains("minecraft:exploration_map"),
            "the exploration map searches the world");
        assertFalse(LootTableScan.pureTypes().contains("minecraft:storage"),
            "the storage provider writes the command storage and can read from disk");
        assertTrue(LootFixture.loot().lookup().lookup(Registries.PREDICATE).isPresent(),
            "the fixture must have the predicate registry the reference cases point into");
    }
}
