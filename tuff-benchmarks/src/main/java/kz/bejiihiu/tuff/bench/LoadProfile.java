package kz.bejiihiu.tuff.bench;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Deterministic load shapes driven through the server console.
 *
 * <p>The stand has no client bots: a run is one server process plus commands sent to its console, so
 * every profile is produced by real server work - block entities, mob AI, container contents, entity
 * movement, chunk tickets - rather than by simulated numbers. The five profiles are the ones the
 * product owner asked for, and each one names the part of the server it loads:
 *
 * <ul>
 *     <li>{@code farm} - hopper/furnace columns that keep smelting, the block-entity load of a farm;</li>
 *     <li>{@code paths} - husks that repath forever to an invulnerable villager on a pillar they cannot
 *     climb, the entity-AI load of a mob farm or a raid;</li>
 *     <li>{@code maps} - maps held in the main hand of connected players and carried around a fixed
 *     circle, plus frames and chests, the map-band cost and the container side of the feature;</li>
 *     <li>{@code tracking} - walkers teleported along a fixed circle every sample, the moving-entity
 *     side of entity tracking;</li>
 *     <li>{@code churn} - force-loaded areas, mobs and one spare area loaded and unloaded on a fixed
 *     beat, which is chunk load/unload and entity join/leave.</li>
 * </ul>
 *
 * <p>Two limits are stated rather than hidden. There are no players summoned by the stand itself, so
 * the map profile drives the band through players that are connected to the run and refuses to start
 * without them; a run where they are missing is invalid instead of quietly measuring an empty world.
 * No tracker sends packets: the profiles drive the server-side half of those systems. Player join and
 * leave is approximated by chunk and entity lifecycle, which is the work the server does for a joining
 * player's world. Both facts are written into every report.
 *
 * <p>Scheduling is keyed off the sample index, never off wall-clock time: sample {@code n} always sends
 * the same commands, so a run that drifts still fires every beat, and two runs of one profile send the
 * same program in the same order.
 */
enum LoadProfile {

    /** Hoppers and furnaces that keep moving and smelting items. */
    FARM(
        "farm",
        "hopper -> furnace -> hopper -> chest columns, continuously refilled",
        "block entities: hoppers moving items and furnaces smelting"
    ),

    /** Mobs that keep recomputing a path to a target they cannot reach. */
    PATHS(
        "paths",
        "husks repathing to a villager on a pillar they cannot climb",
        "entity AI and the pathfinder"
    ),

    /** Maps held in the hands of connected players, with frames and chests around them. */
    MAPS(
        "maps",
        "maps in connected players' main hands, walked along a fixed circle, plus frames and chests",
        "MapItem.update colour bands, map block entities and container contents"
    ),

    /** Many entities moving across chunk borders every sample. */
    TRACKING(
        "tracking",
        "armour-stand walkers teleported along a fixed circle every sample",
        "entity movement and section updates"
    ),

    /** Tickets, mobs and one spare area cycling on a fixed beat. */
    CHURN(
        "churn",
        "areas and mobs dropped and re-added, plus a spare area loaded and unloaded",
        "chunk load/unload and entity lifecycle"
    );

    private final String cli;
    private final String what;
    private final String loads;

    /** Radius of the circle the map carriers walk, in blocks. */
    private static final int CARRIER_RADIUS = 12;

    /** Steps of that circle, one per sample. */
    private static final int CARRIER_STEPS = 32;

    /** Materials the map canvas is painted with; map colours are one id each. */
    private static final String[] CANVAS_BLOCKS = {
        "minecraft:stone", "minecraft:sand", "minecraft:dirt", "minecraft:grass_block"
    };

    LoadProfile(final String cli, final String what, final String loads) {
        this.cli = cli;
        this.what = what;
        this.loads = loads;
    }

    /**
     * Returns the value accepted on the command line.
     *
     * @return the CLI name
     */
    String cli() {
        return this.cli;
    }

    /**
     * Returns what the profile builds, one line.
     *
     * @return the description
     */
    String what() {
        return this.what;
    }

    /**
     * Returns which server subsystem the profile loads.
     *
     * @return the subsystem
     */
    String loads() {
        return this.loads;
    }

    /**
     * Parses a profile name.
     *
     * @param raw CLI name, case insensitive
     * @return the profile
     * @throws IllegalArgumentException if the name is unknown
     */
    static LoadProfile parse(final String raw) {
        final String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (final LoadProfile profile : values()) {
            if (profile.cli.equals(normalized)) {
                return profile;
            }
        }
        throw new IllegalArgumentException(
            "unknown profile '" + raw + "'; expected farm, paths, maps, tracking or churn"
        );
    }

    /**
     * Returns the commands that build the starting state, sent once after the server is up.
     *
     * @param spec load shape
     * @return console commands without the leading slash
     */
    List<String> setup(final LoadSpec spec) {
        final List<String> commands = base(spec);
        switch (this) {
            case FARM -> {
                for (int area = 0; area < spec.areas(); ++area) {
                    commands.addAll(farmColumns(spec, area, true));
                }
            }
            case PATHS -> {
                for (int area = 0; area < spec.areas(); ++area) {
                    commands.addAll(pathPrey(spec, area));
                    commands.addAll(pathHusks(spec, area));
                }
            }
            case MAPS -> {
                for (int area = 0; area < spec.areas(); ++area) {
                    commands.addAll(mapFrames(spec, area));
                    commands.addAll(mapChests(spec, area));
                    commands.addAll(mapCanvas(spec, area));
                }
                commands.addAll(mapCarriers(spec));
            }
            case TRACKING -> {
                for (int area = 0; area < spec.areas(); ++area) {
                    commands.addAll(walkers(spec, area));
                }
            }
            case CHURN -> {
                for (int area = 0; area < spec.areas(); ++area) {
                    commands.addAll(spec.summonGrid(
                        area,
                        spec.churnEntities(),
                        LoadSpec.GROUND_Y,
                        spec.churnEntityType(),
                        "{PersistenceRequired:1b,Silent:1b,NoAI:1b}",
                        3
                    ));
                }
            }
        }
        return List.copyOf(commands);
    }

    /**
     * Returns the commands due at one sample boundary.
     *
     * <p>The step is the number of the sample inside the current phase, not the elapsed time, so a beat
     * cannot be skipped when the sampler drifts: with a five second interval the tenth beat lands on
     * sample ten, not on the second the wall clock happens to print.
     *
     * @param spec         load shape
     * @param step         sample index inside the phase, starting at zero
     * @param sampleMillis sampling interval
     * @return commands to send before the next sample, possibly empty
     */
    List<String> periodic(final LoadSpec spec, final long step, final int sampleMillis) {
        return switch (this) {
            case FARM -> refill(spec, step, sampleMillis);
            case PATHS -> List.of();
            case MAPS -> mapBeat(spec, step, sampleMillis);
            case TRACKING -> walk(spec, step);
            case CHURN -> churn(spec, step, sampleMillis);
        };
    }

    /**
     * Returns what the server must show for this profile to have produced its load.
     *
     * <p>A profile that quietly fails to summon anything would still produce a beautiful tick series
     * of an empty world, so the run is checked against the plan instead of being trusted.
     *
     * @param spec load shape
     * @return the expectation
     */
    Expectation expectation(final LoadSpec spec) {
        final int areas = spec.areas();
        return switch (this) {
            case FARM -> new Expectation(
                areas, 0, Integer.MAX_VALUE, 32 * areas, 0, "hopper/furnace columns ticking"
            );
            case PATHS -> new Expectation(
                areas,
                Math.max(1, (spec.pathMobs() + 1) * areas * 3 / 4),
                Integer.MAX_VALUE,
                32 * areas,
                0,
                "husks and their prey alive and pathing"
            );
            case MAPS -> new Expectation(
                areas,
                0,
                Integer.MAX_VALUE,
                32 * areas,
                Math.max(1, spec.mapCarriers()),
                "map carriers holding a main-hand map, frames and chests present"
            );
            case TRACKING -> new Expectation(
                areas,
                Math.max(1, spec.trackEntities() * areas * 3 / 4),
                Integer.MAX_VALUE,
                32 * areas,
                0,
                "walkers alive and moving"
            );
            case CHURN -> new Expectation(
                Math.max(1, areas - 2),
                Math.max(1, spec.churnEntities() * areas * 2 / 5),
                spec.churnEntities() * areas * 5 / 4,
                16 * areas,
                0,
                "mobs cycling with the areas"
            );
        };
    }

    /**
     * Checks a measured window against the plan of this profile.
     *
     * @param spec     load shape
     * @param regions  median region count of the measurement window, may be {@code NaN}
     * @param entities median entity count of the measurement window, may be {@code NaN}
     * @param chunks   median loaded chunk count of the measurement window, may be {@code NaN}
     * @param players  median player count of the measurement window, may be {@code NaN}
     * @return one reason per failed bound, empty when the load is there
     */
    List<String> verify(
        final LoadSpec spec,
        final double regions,
        final double entities,
        final double chunks,
        final double players
    ) {
        final Expectation expectation = expectation(spec);
        final List<String> reasons = new ArrayList<>(3);
        if (!Double.isFinite(regions) || regions < expectation.minRegions()) {
            reasons.add("profile_load_absent: regions " + number(regions)
                + " below " + expectation.minRegions());
        }
        if (!Double.isFinite(chunks) || chunks < expectation.minChunks()) {
            reasons.add("profile_load_absent: chunks " + number(chunks)
                + " below " + expectation.minChunks());
        }
        // players are load here: a map is only ticked from a main hand, so a run without carriers
        // measures nothing and must say so instead of producing a clean series of an empty world
        if (expectation.minPlayers() > 0
            && (!Double.isFinite(players) || players < expectation.minPlayers())) {
            reasons.add("profile_load_absent: players " + number(players)
                + " below " + expectation.minPlayers());
        }
        if (expectation.minEntities() > 0) {
            if (!Double.isFinite(entities) || entities < expectation.minEntities()) {
                reasons.add("profile_load_absent: entities " + number(entities)
                    + " below " + expectation.minEntities());
            } else if (entities > expectation.maxEntities()) {
                reasons.add("profile_load_absent: entities " + number(entities)
                    + " above " + expectation.maxEntities());
            }
        }
        return List.copyOf(reasons);
    }

    private static String number(final double value) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.1f", value) : "unreadable";
    }

    private static List<String> base(final LoadSpec spec) {
        final List<String> commands = new ArrayList<>(8 + spec.areas());
        commands.add("gamerule doMobSpawning false");
        commands.add("gamerule doDaylightCycle false");
        commands.add("gamerule doWeatherCycle false");
        commands.add("gamerule randomTickSpeed 0");
        commands.add("gamerule doFireTick false");
        commands.add("gamerule mobGriefing false");
        commands.add("time set 6000");
        // a world copied from the template must not bring the template's own entities or tickets with it
        commands.add("kill @e[type=!minecraft:player]");
        commands.add("forceload remove all");
        for (int area = 0; area < spec.areas(); ++area) {
            commands.add(spec.forceLoadCommand(area));
        }
        return commands;
    }

    private static List<String> farmColumns(final LoadSpec spec, final int area, final boolean stocked) {
        final int[] bounds = spec.bounds(area);
        final int top = LoadSpec.GROUND_Y + 3;
        final List<String> commands = new ArrayList<>(spec.farmUnits() * 7);
        for (int unit = 0; unit < spec.farmUnits(); ++unit) {
            final int x = bounds[0] + 4 + unit % 4 * 4;
            final int z = bounds[1] + 4 + unit / 4 * 5;
            if (stocked) {
                commands.add("setblock " + x + ' ' + top + ' ' + z + " minecraft:hopper[facing=down]");
                commands.add("setblock " + x + ' ' + (top - 1) + ' ' + z + " minecraft:furnace");
                commands.add("setblock " + x + ' ' + (top - 2) + ' ' + z + " minecraft:hopper[facing=down]");
                commands.add("setblock " + x + ' ' + (top - 3) + ' ' + z + " minecraft:chest");
            }
            commands.add("item replace block " + x + ' ' + (top - 1) + ' ' + z
                + " container.0 with minecraft:raw_iron 32");
            commands.add("item replace block " + x + ' ' + (top - 1) + ' ' + z
                + " container.1 with minecraft:coal 16");
            commands.add("item replace block " + x + ' ' + top + ' ' + z
                + " container.0 with minecraft:raw_iron 64");
        }
        return List.copyOf(commands);
    }

    private static List<String> refill(final LoadSpec spec, final long step, final int sampleMillis) {
        if (step % steps(20, sampleMillis) != 0L) {
            return List.of();
        }
        final List<String> commands = new ArrayList<>(spec.areas() * spec.farmUnits() * 3);
        for (int area = 0; area < spec.areas(); ++area) {
            commands.addAll(farmColumns(spec, area, false));
        }
        return List.copyOf(commands);
    }

    private static List<String> pathPrey(final LoadSpec spec, final int area) {
        final int[] centre = spec.centre(area);
        final int pillarTop = LoadSpec.GROUND_Y + 4;
        final int reach = spec.ringRadius(16) - 2;
        final List<String> commands = new ArrayList<>(6);
        // a pillar the husks cannot climb and a prey they cannot hurt: the target stays valid forever
        commands.add("fill " + centre[0] + ' ' + LoadSpec.SURFACE_Y + ' ' + centre[1] + ' '
            + centre[0] + ' ' + pillarTop + ' ' + centre[1] + " minecraft:stone");
        commands.add(LoadSpec.summon(
            centre[0],
            pillarTop + 1,
            centre[1],
            "villager",
            "{PersistenceRequired:1b,Silent:1b,NoAI:1b,Invulnerable:1b}"
        ));
        // some cover forces the pathfinder to plan around something instead of walking straight
        commands.add("fill " + (centre[0] - reach) + ' ' + LoadSpec.GROUND_Y + ' ' + (centre[1] - 4) + ' '
            + (centre[0] - reach / 2) + ' ' + (LoadSpec.GROUND_Y + 2) + ' ' + (centre[1] - 4) + " minecraft:stone");
        commands.add("fill " + (centre[0] + reach / 2) + ' ' + LoadSpec.GROUND_Y + ' ' + (centre[1] + 4) + ' '
            + (centre[0] + reach) + ' ' + (LoadSpec.GROUND_Y + 2) + ' ' + (centre[1] + 4) + " minecraft:stone");
        return List.copyOf(commands);
    }

    private static List<String> pathHusks(final LoadSpec spec, final int area) {
        final int count = spec.pathMobs();
        if (count <= 0) {
            return List.of();
        }
        final int[] centre = spec.centre(area);
        final int radius = spec.ringRadius(24);
        final List<String> commands = new ArrayList<>(count);
        for (int husk = 0; husk < count; ++husk) {
            final double angle = 2.0d * Math.PI * husk / count;
            commands.add(LoadSpec.summon(
                centre[0] + (int) Math.round(radius * Math.cos(angle)),
                LoadSpec.GROUND_Y,
                centre[1] + (int) Math.round(radius * Math.sin(angle)),
                "husk",
                "{PersistenceRequired:1b,Silent:1b}"
            ));
        }
        return List.copyOf(commands);
    }

    private static List<String> mapFrames(final LoadSpec spec, final int area) {
        final int count = spec.mapFrames();
        if (count <= 0) {
            return List.of();
        }
        final int[] bounds = spec.bounds(area);
        final int wallZ = bounds[1] + 12;
        final int wallX = bounds[0] + 4;
        final List<String> commands = new ArrayList<>(count + 1);
        commands.add("fill " + wallX + ' ' + LoadSpec.GROUND_Y + ' ' + wallZ + ' '
            + (wallX + count * 2) + ' ' + (LoadSpec.GROUND_Y + 2) + ' ' + wallZ + " minecraft:stone");
        for (int frame = 0; frame < count; ++frame) {
            commands.add("setblock " + (wallX + 1 + frame * 2) + ' ' + (LoadSpec.GROUND_Y + 1) + ' '
                + (wallZ + 1)
                + " minecraft:item_frame[facing=south]{Item:{id:\"minecraft:filled_map\",count:1}}");
        }
        return List.copyOf(commands);
    }

    private static List<String> mapChests(final LoadSpec spec, final int area) {
        final int chests = spec.mapChests();
        if (chests <= 0) {
            return List.of();
        }
        final int[] bounds = spec.bounds(area);
        final int shelfZ = bounds[1] + 20;
        final List<String> commands = new ArrayList<>(chests * 28);
        for (int chest = 0; chest < chests; ++chest) {
            final int x = bounds[0] + 6 + chest * 2;
            final int z = shelfZ;
            commands.add("setblock " + x + ' ' + LoadSpec.GROUND_Y + ' ' + z + " minecraft:chest");
            for (int slot = 0; slot < 27; ++slot) {
                commands.add("item replace block " + x + ' ' + LoadSpec.GROUND_Y + ' ' + z
                    + " container." + slot + " with minecraft:filled_map 1");
            }
        }
        return List.copyOf(commands);
    }

    /**
     * Paints a fixed pattern under the carrier ring.
     *
     * <p>A map only recomputes the rest of its window when a pixel it just computed changed colour,
     * and a superflat floor is one colour everywhere: without a pattern a moving carrier would refresh
     * a single band per tick and the expensive branch would never run. The material of a block is a
     * pure function of its coordinates, so two runs paint the same canvas and the same teleport changes
     * the same pixels.
     *
     * @param spec load shape
     * @param area area index
     * @return block commands
     */
    private static List<String> mapCanvas(final LoadSpec spec, final int area) {
        final int[] centre = spec.centre(area);
        final int reach = CARRIER_RADIUS;
        final List<String> commands = new ArrayList<>((2 * reach + 1) * (2 * reach + 1));
        for (int dx = -reach; dx <= reach; ++dx) {
            for (int dz = -reach; dz <= reach; ++dz) {
                final int x = centre[0] + dx;
                final int z = centre[1] + dz;
                final String block = CANVAS_BLOCKS[Math.floorMod(x * 7 + z * 13, CANVAS_BLOCKS.length)];
                commands.add("setblock " + x + ' ' + LoadSpec.SURFACE_Y + ' ' + z + ' ' + block);
            }
        }
        return List.copyOf(commands);
    }

    /**
     * Puts every connected player's map into the slot that actually ticks it.
     *
     * <p>Only {@code MAINHAND} reaches {@code MapItem.update}: the inventory tick passes that slot for
     * the selected hotbar entry and {@code null} for everything else, and frames and chests never call
     * update at all. The stack is moved, not minted - a map needs saved data, and only a player can
     * create it - so the carrier brings a real map in its first hotbar slot and the profile relocates
     * it. A profile without carriers is refused instead of running an undriven world.
     *
     * @param spec load shape
     * @return carrier commands
     * @throws IllegalArgumentException when the profile would drive no update at all
     */
    private static List<String> mapCarriers(final LoadSpec spec) {
        if (spec.mapCarriers() <= 0) {
            throw new IllegalArgumentException(
                "the maps profile needs at least one map carrier: a map is only ticked from a player's "
                    + "main hand, and maps in item frames or chests never reach MapItem.update"
            );
        }
        // execute as each carrier so the source slot is that carrier's own inventory, not the console's;
        // the selector carries the count, so the program and its hash change with the knob
        return List.of("execute as " + carrierSelector(spec)
            + " run item replace entity @s weapon.mainhand from entity @s hotbar.0");
    }

    /**
     * Returns the selector of the carriers the profile drives.
     *
     * <p>The limit is the planned count: with more clients connected the extra ones are left alone, so
     * the update count per tick is the number the budget claims instead of "however many showed up".
     *
     * @param spec load shape
     * @return a player selector with a limit
     */
    private static String carrierSelector(final LoadSpec spec) {
        return "@a[limit=" + spec.mapCarriers() + ']';
    }

    /**
     * Returns the commands of one sample: the container beat and the carrier step.
     *
     * @param spec         load shape
     * @param step         sample index inside the phase
     * @param sampleMillis sampling interval
     * @return commands of this sample
     */
    private static List<String> mapBeat(final LoadSpec spec, final long step, final int sampleMillis) {
        if (spec.mapCarriers() <= 0) {
            return rotateMap(spec, step, sampleMillis);
        }
        final List<String> commands = new ArrayList<>(2);
        commands.addAll(rotateMap(spec, step, sampleMillis));
        final int[] centre = spec.centre(0);
        final int radius = Math.min(CARRIER_RADIUS, spec.ringRadius(CARRIER_RADIUS));
        final double angle = 2.0d * Math.PI * (step % CARRIER_STEPS) / CARRIER_STEPS;
        final int x = centre[0] + (int) Math.round(radius * Math.cos(angle));
        final int z = centre[1] + (int) Math.round(radius * Math.sin(angle));
        final int yaw = (int) Math.floorMod(Math.round(Math.toDegrees(angle)), 360L);
        // every step moves at least one block on one axis, so the band under the carrier changes: radius
        // 12 with 32 steps is a chord of 2.35 blocks and the smallest axis delta is 1.6 blocks
        commands.add("tp " + carrierSelector(spec) + ' ' + x + ' ' + LoadSpec.GROUND_Y + ' ' + z + ' '
            + yaw + " 0");
        return List.copyOf(commands);
    }

    /**
     * Returns what the band path must cost for this profile.
     *
     * @param spec         load shape
     * @param sampleMillis sampling interval
     * @return the counted budget, zero carriers for profiles that do not drive a hand map
     */
    MapBudget mapBudget(final LoadSpec spec, final int sampleMillis) {
        return MapBudget.of(this == MAPS ? spec.mapCarriers() : 0, sampleMillis);
    }

    private static List<String> rotateMap(final LoadSpec spec, final long step, final int sampleMillis) {        if (spec.mapChests() <= 0 || step % steps(30, sampleMillis) != 0L) {
            return List.of();
        }
        final long round = step / steps(30, sampleMillis);
        final List<String> commands = new ArrayList<>(spec.areas());
        for (int area = 0; area < spec.areas(); ++area) {
            final int[] bounds = spec.bounds(area);
            final int chest = (int) (round % spec.mapChests());
            final int x = bounds[0] + 6 + chest * 2;
            final int slot = (int) (round % 27L);
            commands.add("item replace block " + x + ' ' + LoadSpec.GROUND_Y + ' ' + (bounds[1] + 20)
                + " container." + slot + " with minecraft:filled_map 1");
        }
        return List.copyOf(commands);
    }

    private static List<String> walkers(final LoadSpec spec, final int area) {
        final int count = spec.trackEntities();
        if (count <= 0) {
            return List.of();
        }
        final int[] centre = spec.centre(area);
        final int maxRadius = spec.ringRadius(32);
        final List<String> commands = new ArrayList<>(count);
        for (int walker = 0; walker < count; ++walker) {
            final int[] position = walkPosition(centre, count, walker, 0L, maxRadius);
            commands.add(LoadSpec.summon(
                position[0],
                LoadSpec.GROUND_Y + 2,
                position[1],
                "armor_stand",
                "{Tags:[\"" + walkerTag(area, walker) + "\"],NoGravity:1b,Invulnerable:1b,Silent:1b,"
                    + "PersistenceRequired:1b,Marker:0b}"
            ));
        }
        return List.copyOf(commands);
    }

    private static List<String> walk(final LoadSpec spec, final long step) {
        final int count = spec.trackEntities();
        if (count <= 0) {
            return List.of();
        }
        final int maxRadius = spec.ringRadius(32);
        final List<String> commands = new ArrayList<>(spec.areas() * count);
        for (int area = 0; area < spec.areas(); ++area) {
            final int[] centre = spec.centre(area);
            for (int walker = 0; walker < count; ++walker) {
                final int[] position = walkPosition(centre, count, walker, step, maxRadius);
                commands.add("tp @e[tag=" + walkerTag(area, walker) + ",limit=1] "
                    + position[0] + ' ' + (LoadSpec.GROUND_Y + 2) + ' ' + position[1]);
            }
        }
        return List.copyOf(commands);
    }

    private static int[] walkPosition(
        final int[] centre,
        final int count,
        final int walker,
        final long step,
        final int maxRadius
    ) {
        // each walker owns a lane on a ring and advances along it: the position is a pure function of
        // the index and the sample number, so two runs move identically and nobody drifts out of bounds
        final double angle = 2.0d * Math.PI * walker / count + step * 0.02d;
        final int radius = Math.min(8 + walker % 5 * 6, maxRadius);
        return new int[] {
            centre[0] + (int) Math.round(radius * Math.cos(angle)),
            centre[1] + (int) Math.round(radius * Math.sin(angle))
        };
    }

    private static String walkerTag(final int area, final int walker) {
        return "tuff-track-" + area + '-' + walker;
    }

    private static List<String> churn(final LoadSpec spec, final long step, final int sampleMillis) {
        final List<String> commands = new ArrayList<>(6);
        final long beat = steps(10, sampleMillis);
        if (step % beat == 0L) {
            final long round = step / beat;
            final int area = (int) (round % spec.areas());
            commands.add(spec.unforceLoadCommand(area));
            // the area dropped three beats ago comes back, so the region count oscillates instead of
            // only falling; floorMod keeps the index legal for a block of one or two areas
            commands.add(spec.forceLoadCommand(Math.floorMod(area + spec.areas() - 3, spec.areas())));
            final int slice = Math.max(1, spec.churnEntities() / 8);
            final int target = (area + 1) % spec.areas();
            final int[] bounds = spec.bounds(target);
            final int x = (bounds[0] + bounds[2]) / 2;
            final int z = (bounds[1] + bounds[3]) / 2;
            commands.add("kill @e[type=minecraft:" + spec.churnEntityType() + ",x=" + x
                + ",y=" + LoadSpec.GROUND_Y + ",z=" + z + ",distance=..64,limit=" + slice + ']');
            final int radius = spec.ringRadius(20);
            for (int mob = 0; mob < slice; ++mob) {
                final double angle = 2.0d * Math.PI * mob / slice + round * 0.3d;
                commands.add(LoadSpec.summon(
                    x + (int) Math.round(radius * Math.cos(angle)),
                    LoadSpec.GROUND_Y,
                    z + (int) Math.round(radius * Math.sin(angle)),
                    spec.churnEntityType(),
                    "{PersistenceRequired:1b,Silent:1b,NoAI:1b}"
                ));
            }
        }
        final long spareBeat = steps(20, sampleMillis);
        if (step % spareBeat == 0L) {
            // one extra area is loaded and unloaded forever: fresh chunks when it comes back, a real
            // unload when it goes, and it never touches the areas the measurement keeps alive
            final int spare = spec.areas();
            commands.add((step / spareBeat) % 2L == 0L
                ? spec.forceLoadCommand(spare)
                : spec.unforceLoadCommand(spare));
        }
        return List.copyOf(commands);
    }

    /**
     * Converts a wall-clock interval into a number of samples.
     *
     * @param seconds      interval
     * @param sampleMillis sampling interval
     * @return at least one sample
     */
    static long steps(final int seconds, final int sampleMillis) {
        return Math.max(1L, seconds * 1_000L / Math.max(1, sampleMillis));
    }

    /**
     * The load a profile promises.
     *
     * @param minRegions  regions that must be ticking
     * @param minEntities entities that must exist
     * @param maxEntities upper bound, or {@link Integer#MAX_VALUE} when the profile does not grow
     * @param minChunks   loaded chunks that must exist
     * @param minPlayers  players that must be connected and driving a hand-held load
     * @param note        what the numbers mean
     */
    record Expectation(
        int minRegions,
        int minEntities,
        int maxEntities,
        int minChunks,
        int minPlayers,
        String note
    ) {

        /**
         * Serialises the expectation into the manifest, so the plan is auditable after the run.
         *
         * @return ordered map with snake case keys
         */
        Map<String, Object> toMap() {
            final Map<String, Object> map = new LinkedHashMap<>();
            map.put("min_regions", this.minRegions);
            map.put("min_entities", this.minEntities);
            map.put("max_entities", this.maxEntities == Integer.MAX_VALUE ? -1 : this.maxEntities);
            map.put("min_chunks", this.minChunks);
            map.put("min_players", this.minPlayers);
            map.put("note", this.note);
            return map;
        }
    }
}
