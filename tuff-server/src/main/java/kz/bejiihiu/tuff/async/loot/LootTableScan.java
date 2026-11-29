package kz.bejiihiu.tuff.async.loot;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import org.jspecify.annotations.Nullable;

/**
 * Decides whether a loot table can be rolled without the world.
 *
 * <p>The loot API has no entry point that does not take a {@code LootParams}, and a {@code LootParams}
 * always carries a level. What a roll may read from that level is therefore not a matter of taste but of
 * what the table does, and this class answers it before anything is submitted. It answers with
 * <b>allowlists</b>, because a denylist has two holes that are both reachable from a data pack: an
 * unlisted construct runs, and a reference to a data pack element is a bare id string that the table's
 * JSON does not describe at all.
 *
 * <p>Three rules, all of them refusals:
 *
 * <ol>
 *     <li>the declared parameter set may require nothing beyond {@code ORIGIN} and must allow it;</li>
 *     <li>every construct the table mentions - inline or nested - must be one of the
 *     {@link #PURE_TYPES} names. The set of "construct names" is read from the live type registries, so
 *     a type registered later is not in the allowlist and is refused; the
 *     {@code everyRegisteredConstructIsClassified} test keeps the allowlist and the deny list in step
 *     with those registries, so a new upstream construct cannot pass unnoticed;</li>
 *     <li>a reference to a data pack element - {@code "modifier": "ns:id"}, {@code "condition": "ns:id"},
 *     {@code "count": "ns:id"}, a bare string in a {@code conditions} or {@code functions} list - is
 *     refused. The element's content is not in this table's JSON, so it cannot be checked here, and
 *     checking only its type would miss the references inside it. The same goes for any string that
 *     resolves in an element registry, wherever it sits.</li>
 * </ol>
 *
 * <p>And one more: a key that names a context the snapshot does not have - an entity, a block, a tool, a
 * damage source, a {@code source} of components - refuses the table, because the worker would answer a
 * different question than the region.
 *
 * <p>A table that fails any of them is unpacked inline and the reason is counted. The answer is cached per
 * table instance, so a reload that produces new instances invalidates it by construction.
 */
final class LootTableScan {

    /**
     * Keys that name a context the snapshot does not have. {@code origin} is deliberately absent: it is
     * the one parameter this path does provide. {@code target} is absent too: it is {@code set_name}'s
     * name slot and the scoreboard's holder, and the constructs that read an entity through it are
     * refused by name instead.
     */
    private static final Set<String> CONTEXT_KEYS = Set.of(
        "entity", "source", "this_entity", "tool", "block_entity", "block_state", "block_pos",
        "explosion_radius", "damage_source", "killer", "direct_killer", "attacker",
        "direct_attacker", "last_damage_player", "interacting_entity", "target_entity"
    );

    /**
     * Keys whose string value is a reference to a data pack element rather than an inline construct.
     */
    private static final Set<String> REFERENCE_KEYS = Set.of(
        "modifier", "condition", "count", "rolls", "bonus_rolls", "levels", "duration", "slot_source",
        "fallback", "term", "value"
    );

    /**
     * Lists whose elements may be bare references instead of inline objects.
     */
    private static final Set<String> REFERENCE_LISTS = Set.of("modifier", "conditions", "functions");

    /**
     * Element registries a reference can point into, used for the value level safety net.
     *
     * <p>The loot table registry is not here: a nested table is reached through an entry of type
     * {@code minecraft:loot_table}, which is not allowed at all, and its ids collide with the
     * {@code random_sequence} field every table carries.
     */
    private static final List<ResourceKey<? extends Registry<?>>> ELEMENT_REGISTRIES = List.of(
        Registries.ITEM_MODIFIER,
        Registries.PREDICATE,
        Registries.SLOT_SOURCE,
        Registries.CONTEXT_INT_PROVIDER,
        Registries.CONTEXT_FLOAT_PROVIDER
    );

    /**
     * Constructs a worker may run.
     *
     * <p>Every name here was read against its implementation: it either reads no context parameter at all,
     * or reads only the origin, and it touches the level only through {@code registryAccess()},
     * {@code enabledFeatures()} or the splitter flag - all immutable. Anything that reads an entity, a
     * block, a tool, a damage source, the scoreboard, the command storage, the environment or the
     * recipe book is on the other list.
     */
    private static final Set<String> PURE_TYPES = Set.copyOf(List.of(
        // entries: the ones that only pick and wrap items
        "minecraft:empty", "minecraft:item", "minecraft:tag", "minecraft:slots",
        "minecraft:alternatives", "minecraft:sequence", "minecraft:group",
        // functions: item construction, components, and the registry lookups
        "minecraft:set_count", "minecraft:set_item", "minecraft:set_enchantments",
        "minecraft:set_custom_data", "minecraft:set_components", "minecraft:set_damage",
        "minecraft:set_attributes", "minecraft:set_name", "minecraft:set_stew_effect",
        "minecraft:set_contents", "minecraft:modify_contents", "minecraft:filtered",
        "minecraft:limit_count", "minecraft:set_loot_table", "minecraft:set_lore",
        "minecraft:set_banner_pattern", "minecraft:set_potion", "minecraft:set_random_dyes",
        "minecraft:set_random_potion", "minecraft:set_instrument", "minecraft:sequence",
        "minecraft:set_fireworks", "minecraft:set_firework_explosion", "minecraft:set_book_cover",
        "minecraft:set_written_book_pages", "minecraft:set_writable_book_pages", "minecraft:toggle_tooltips",
        "minecraft:set_ominous_bottle_amplifier", "minecraft:set_custom_model_data", "minecraft:discard",
        "minecraft:enchant_randomly", "minecraft:enchant_with_levels",
        // conditions: pure combinators and value checks
        "minecraft:inverted", "minecraft:any_of", "minecraft:all_of", "minecraft:random_chance",
        "minecraft:int_value_check", "minecraft:float_value_check",
        // integer providers: arithmetic and the two basic distributions
        "minecraft:abs", "minecraft:avg", "minecraft:binomial", "minecraft:conditional",
        "minecraft:constant", "minecraft:sub", "minecraft:from_float", "minecraft:max", "minecraft:min",
        "minecraft:floor_mod", "minecraft:floor_div", "minecraft:mod", "minecraft:div", "minecraft:negate",
        "minecraft:pow", "minecraft:mul", "minecraft:add", "minecraft:uniform", "minecraft:weighted_list",
        // float providers: the same arithmetic, plus trigonometry
        "minecraft:ceil", "minecraft:cos", "minecraft:floor", "minecraft:from_int", "minecraft:round",
        "minecraft:sin", "minecraft:sqrt", "minecraft:truncate",
        // slot sources
        "minecraft:slot_range", "minecraft:limit_slots", "minecraft:group"
    ));

    /**
     * Constructs this path refuses, with the reason it refuses them.
     *
     * <p>Kept explicit and complete against the live registries (the classification test enforces both
     * ends), because "not in the allowlist" is a decision about behaviour and "forgot to look" is not.
     */
    private static final Set<String> IMPURE_TYPES = Set.copyOf(List.of(
        // entries that resolve a table or an entity from the context
        "minecraft:loot_table", "minecraft:dynamic",
        // functions that read the world, an entity, a block, a tool or a recipe
        "minecraft:furnace_smelt", "minecraft:enchanted_count_increase", "minecraft:exploration_map",
        "minecraft:copy_name", "minecraft:apply_bonus", "minecraft:explosion_decay",
        "minecraft:fill_player_head", "minecraft:copy_custom_data", "minecraft:copy_state",
        "minecraft:copy_components",
        // conditions that read the world, an entity, a block, a tool or a damage source
        "minecraft:random_chance_with_enchanted_bonus", "minecraft:entity_properties",
        "minecraft:killed_by_player", "minecraft:entity_scores", "minecraft:match_block",
        "minecraft:match_tool", "minecraft:table_bonus", "minecraft:survives_explosion",
        "minecraft:damage_source_properties", "minecraft:location_check", "minecraft:weather_check",
        "minecraft:time_check", "minecraft:enchantment_active_check",
        "minecraft:environment_attribute_check",
        // providers that read the scoreboard, the command storage, the environment or a collection
        "minecraft:environment_attribute", "minecraft:score", "minecraft:storage",
        "minecraft:number_dispatcher", "minecraft:enchantment_level", "minecraft:length",
        // the slot source that walks a block entity's contents
        "minecraft:contents"
    ));

    /**
     * Verified answers, keyed by table instance.
     *
     * <p>A weak map, so a reload that replaces every table does not keep the old ones alive. Keys are
     * compared by identity, which is what {@code LootTable} does.
     */
    private static final Map<LootTable, Optional<LootUnpackMetrics.Reason>> VERDICTS =
        Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Type registries a construct name can come from.
     */
    private static final List<Registry<?>> TYPE_REGISTRIES = List.of(
        BuiltInRegistries.LOOT_POOL_ENTRY_TYPE,
        BuiltInRegistries.LOOT_FUNCTION_TYPE,
        BuiltInRegistries.LOOT_CONDITION_TYPE,
        BuiltInRegistries.CONTEXT_INT_PROVIDER_TYPE,
        BuiltInRegistries.CONTEXT_FLOAT_PROVIDER_TYPE,
        BuiltInRegistries.SLOT_SOURCE_TYPE
    );

    private LootTableScan() {
    }

    /**
     * Checks whether the table may be rolled on a worker.
     *
     * @param table   table to check
     * @param lookup  registries the table serializes against, and the element registries a reference may
     *                point into
     * @return {@code null} when the table is world independent, otherwise why it is not
     */
    static LootUnpackMetrics.@Nullable Reason refusal(final LootTable table, final HolderLookup.Provider lookup) {
        final @Nullable Optional<LootUnpackMetrics.Reason> cached = VERDICTS.get(table);
        if (cached != null) {
            return cached.orElse(null);
        }
        final Optional<LootUnpackMetrics.Reason> verdict = Optional.ofNullable(scan(table, lookup));
        VERDICTS.put(table, verdict);
        return verdict.orElse(null);
    }

    private static LootUnpackMetrics.@Nullable Reason scan(final LootTable table, final HolderLookup.Provider lookup) {
        if (!table.getParamSet().allowed().contains(LootContextParams.ORIGIN)
            || !table.getParamSet().required().stream().allMatch(key -> key == LootContextParams.ORIGIN)) {
            return LootUnpackMetrics.Reason.CONTEXT;
        }
        // the table holds registry holders, so it only serializes with registry aware ops
        final RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, lookup);
        final Optional<JsonElement> encoded = LootTable.DIRECT_CODEC.encodeStart(ops, table).result();
        if (encoded.isEmpty()) {
            return LootUnpackMetrics.Reason.CONTEXT;
        }
        return mentionsContext(encoded.get(), lookup, "") ? LootUnpackMetrics.Reason.CONTEXT : null;
    }

    /**
     * Walks the serialized table looking for anything a worker must not read.
     *
     * @param element   serialized table, or any part of it
     * @param lookup    element registries a reference may point into
     * @param parentKey key the element sits under, empty at the root
     * @return {@code true} when the table cannot be rolled without the world
     */
    private static boolean mentionsContext(
        final JsonElement element,
        final HolderLookup.Provider lookup,
        final String parentKey
    ) {
        if (element instanceof JsonObject object) {
            for (final Map.Entry<String, JsonElement> entry : object.entrySet()) {
                final String name = entry.getKey();
                if (CONTEXT_KEYS.contains(name)) {
                    return true;
                }
                final JsonElement value = entry.getValue();
                if (isString(value)) {
                    if (refuses(name, value.getAsString(), lookup, REFERENCE_KEYS.contains(name))) {
                        return true;
                    }
                    continue;
                }
                if (mentionsContext(value, lookup, name)) {
                    return true;
                }
            }
            return false;
        }
        if (element instanceof JsonArray array) {
            for (final JsonElement child : array) {
                if (isString(child)) {
                    if (refuses(parentKey, child.getAsString(), lookup, REFERENCE_LISTS.contains(parentKey))) {
                        return true;
                    }
                    continue;
                }
                if (mentionsContext(child, lookup, parentKey)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Checks one string value.
     *
     * @param key          key the string sits under
     * @param text         the string
     * @param lookup       element registries a reference may point into
     * @param referenceKey whether the key holds a reference when its value is a string
     * @return {@code true} when the string makes the table unfit for a worker
     */
    private static boolean refuses(
        final String key,
        final String text,
        final HolderLookup.Provider lookup,
        final boolean referenceKey
    ) {
        if (isConstruct(text)) {
            // an inline construct: the allowlist decides
            return !PURE_TYPES.contains(text);
        }
        if (referenceKey) {
            // a reference to an element this scan cannot see inside
            return true;
        }
        // a name that resolves in an element registry is a reference wherever it sits
        return isElement(lookup, text);
    }

    /**
     * Reports whether a name is a construct type registered right now.
     *
     * <p>Read from the live registries on every check, not captured once: a type a plugin registers later
     * must not be mistaken for an item or an effect id just because this class was loaded earlier.
     *
     * @param text candidate id
     * @return {@code true} when the id names a registered construct type
     */
    private static boolean isConstruct(final String text) {
        final @Nullable Identifier id = Identifier.tryParse(text);
        if (id == null) {
            return false;
        }
        for (final Registry<?> registry : TYPE_REGISTRIES) {
            if (registry.containsKey(id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reports whether a name is an element of one of the data pack loot registries.
     *
     * @param lookup registries to look in
     * @param text   candidate id
     * @return {@code true} when the id names an element
     */
    private static boolean isElement(final HolderLookup.Provider lookup, final String text) {
        final @Nullable Identifier id = Identifier.tryParse(text);
        if (id == null) {
            return false;
        }
        for (final ResourceKey<? extends Registry<?>> registry : ELEMENT_REGISTRIES) {
            final Optional<? extends HolderLookup.RegistryLookup<?>> found = lookup.lookup(registry);
            if (found.isPresent() && resolves(found.get(), id)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean resolves(final HolderLookup.RegistryLookup<?> registry, final Identifier id) {
        final ResourceKey key = ResourceKey.create((ResourceKey) registry.key(), id);
        return ((HolderLookup.RegistryLookup) registry).get(key).isPresent();
    }

    private static boolean isString(final JsonElement element) {
        return element.isJsonPrimitive() && element.getAsJsonPrimitive().isString();
    }

    /**
     * Returns the constructs this path allows on a worker, for the classification test.
     *
     * @return an immutable set of construct names
     */
    static Set<String> pureTypes() {
        return PURE_TYPES;
    }

    /**
     * Returns the constructs this path refuses, for the classification test.
     *
     * @return an immutable set of construct names
     */
    static Set<String> impureTypes() {
        return IMPURE_TYPES;
    }

    /**
     * Returns every construct name the game registers right now, for the classification test.
     *
     * @return an immutable set of construct names
     */
    static Set<String> registeredTypes() {
        final Set<String> names = new HashSet<>();
        for (final Registry<?> registry : TYPE_REGISTRIES) {
            for (final Identifier id : registry.keySet()) {
                names.add(id.toString());
            }
        }
        return Set.copyOf(names);
    }
}
