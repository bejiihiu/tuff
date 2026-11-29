package kz.bejiihiu.tuff.async.loot;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import org.jspecify.annotations.Nullable;

/**
 * Decides whether a loot table can be rolled without the world.
 *
 * <p>The loot API has no entry point that does not take a {@code LootParams}, and a
 * {@code LootParams} always carries a level. What a roll may read from that level is therefore not a
 * matter of taste but of what the table does, and this class answers it before anything is submitted:
 *
 * <ol>
 *     <li>the declared parameter set may not require anything beyond {@code ORIGIN}, and must allow
 *     it - a table written for an entity, block or command context needs a context this path never
 *     has;</li>
 *     <li>the serialized table may not mention a construct that reads the world or an entity. The
 *     list below is the set of constructs that dereference {@code LootContext.getLevel()} or pull a
 *     context parameter other than the origin: structure search, block state lookups, weather and
 *     time, entity and damage source properties, and the functions that read the looting entity;</li>
 *     <li>the table may not reference another table. The reference would be resolved against a
 *     registry snapshot the worker cannot re-read, and the referenced table is not scanned here, so a
 *     reference is treated as unknown and unpacked inline.</li>
 * </ol>
 *
 * <p>A table that fails any of them is unpacked inline. The answer is cached per table instance, so a
 * reload that produces new instances invalidates it by construction.
 */
final class LootTableScan {

    /**
     * Keys that carry a context the snapshot does not have.
     */
    private static final Set<String> CONTEXT_KEYS = Set.of(
        "entity", "target", "this_entity", "tool", "block_entity", "block_state", "block_pos",
        "explosion_radius", "damage_source", "killer", "direct_killer", "attacker",
        "direct_attacker", "last_damage_player", "interacting_entity", "target_entity"
    );

    /**
     * Constructs that read the level or an entity while the loot is rolled.
     */
    private static final Set<String> WORLD_CONSTRUCTS = Set.of(
        "minecraft:exploration_map",
        "minecraft:location_check",
        "minecraft:match_block",
        "minecraft:block_state_property",
        "minecraft:time_check",
        "minecraft:weather_check",
        "minecraft:environment_attribute_check",
        "minecraft:copy_state",
        "minecraft:copy_name",
        "minecraft:copy_custom_data",
        "minecraft:entity_properties",
        "minecraft:entity_scores",
        "minecraft:damage_source_properties",
        "minecraft:killed_by_player",
        "minecraft:random_chance_with_looting",
        "minecraft:enchanted_count_increase",
        "minecraft:looting_enchant",
        "minecraft:apply_bonus",
        "minecraft:dynamic",
        "minecraft:smelt",
        "minecraft:furnace_smelt",
        "minecraft:explosion_decay",
        "minecraft:loot_table"
    );

    /**
     * Verified answers, keyed by table instance.
     *
     * <p>A weak map, so a reload that replaces every table does not keep the old ones alive. Keys are
     * compared by identity, which is what {@code LootTable} does.
     */
    private static final Map<LootTable, Optional<LootUnpackMetrics.Reason>> VERDICTS =
        Collections.synchronizedMap(new WeakHashMap<>());

    private LootTableScan() {
    }

    /**
     * Checks whether the table may be rolled on a worker.
     *
     * @param table      table to check
     * @param registries registries the table serializes against
     * @return {@code null} when the table is world independent, otherwise why it is not
     */
    static LootUnpackMetrics.@Nullable Reason refusal(final LootTable table, final RegistryAccess registries) {
        final @Nullable Optional<LootUnpackMetrics.Reason> cached = VERDICTS.get(table);
        if (cached != null) {
            return cached.orElse(null);
        }
        final Optional<LootUnpackMetrics.Reason> verdict = Optional.ofNullable(scan(table, registries));
        VERDICTS.put(table, verdict);
        return verdict.orElse(null);
    }

    private static LootUnpackMetrics.@Nullable Reason scan(final LootTable table, final RegistryAccess registries) {
        if (!table.getParamSet().allowed().contains(LootContextParams.ORIGIN)
            || !table.getParamSet().required().stream().allMatch(key -> key == LootContextParams.ORIGIN)) {
            return LootUnpackMetrics.Reason.CONTEXT;
        }
        // the table holds registry holders, so it only serializes with registry aware ops
        final RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, registries);
        final Optional<JsonElement> encoded = LootTable.DIRECT_CODEC.encodeStart(ops, table).result();
        if (encoded.isEmpty()) {
            return LootUnpackMetrics.Reason.CONTEXT;
        }
        return mentionsContext(encoded.get()) ? LootUnpackMetrics.Reason.CONTEXT : null;
    }

    /**
     * Walks the serialized table looking for a construct or a key that needs more than the origin.
     *
     * @param element serialized table, or any part of it
     * @return {@code true} when the table cannot be rolled without the world
     */
    private static boolean mentionsContext(final JsonElement element) {
        if (element instanceof JsonObject object) {
            for (final Map.Entry<String, JsonElement> entry : object.entrySet()) {
                if (CONTEXT_KEYS.contains(entry.getKey())) {
                    return true;
                }
                final JsonElement value = entry.getValue();
                if (value.isJsonPrimitive() && WORLD_CONSTRUCTS.contains(value.getAsString())) {
                    return true;
                }
                if (mentionsContext(value)) {
                    return true;
                }
            }
            return false;
        }
        if (element instanceof JsonArray array) {
            for (final JsonElement child : array) {
                if (mentionsContext(child)) {
                    return true;
                }
            }
        }
        return false;
    }
}
