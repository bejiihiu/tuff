package kz.bejiihiu.tuff.bench;

import java.util.ArrayList;
import java.util.List;

/**
 * Geometry and size of the synthetic world, identical for every arm of a block.
 *
 * <p>Force-loaded areas are placed far apart so that each one becomes its own region: this is the only
 * way to get more than one ticking region without player clients, and the region count is the whole
 * point of comparing one scheduler with another. The numbers are recorded in the manifest and may not
 * change between arms of the same block.
 *
 * <p>Every count is per area, so a block of four areas produces four times the load. The counts are
 * the scenario: a profile that says "many mobs pathfinding" reads {@code pathMobs} and summons exactly
 * that many, and the run is invalid when the server does not end up with them.
 *
 * @param areas           how many force-loaded areas, 1 to 4
 * @param areaChunks      side of one area in chunks
 * @param areaStep        distance between area origins in chunks
 * @param farmUnits       hopper/furnace columns per area
 * @param pathMobs        husks per area, each repathing to an unreachable villager
 * @param mapFrames       item frames holding a filled map per area
 * @param mapChests       chests full of filled maps per area
 * @param mapCarriers     players that must hold a map in the main hand, per run (not per area)
 * @param trackEntities   walkers per area, teleported along a fixed circle
 * @param churnEntities   mobs per area that the churn profile kills and respawns
 * @param churnEntityType entity id without the {@code minecraft:} namespace, used by churn
 */
record LoadSpec(
    int areas,
    int areaChunks,
    int areaStep,
    int farmUnits,
    int pathMobs,
    int mapFrames,
    int mapChests,
    int mapCarriers,
    int trackEntities,
    int churnEntities,
    String churnEntityType
) {

    /** Highest solid block of the superflat template; the first air block is one above it. */
    static final int SURFACE_Y = -61;

    /** First air block above the surface, where every build starts. */
    static final int GROUND_Y = SURFACE_Y + 1;

    /** Upper bound of per-area counts; a typo must not turn a block into a 30 minute stall. */
    private static final int MAX_COUNT = 512;

    /**
     * Validates the shape.
     *
     * @throws IllegalArgumentException if a size is out of range
     */
    LoadSpec {
        if (areas < 1 || areas > 4) {
            throw new IllegalArgumentException("areas must be in [1, 4], got " + areas);
        }
        if (areaChunks < 1) {
            throw new IllegalArgumentException("areaChunks must be positive, got " + areaChunks);
        }
        if (areaStep < areaChunks) {
            throw new IllegalArgumentException(
                "areaStep " + areaStep + " must be at least areaChunks " + areaChunks
            );
        }
        require(farmUnits, 1, "farmUnits");
        require(pathMobs, 0, "pathMobs");
        require(mapFrames, 0, "mapFrames");
        require(mapChests, 0, "mapChests");
        require(mapCarriers, 0, "mapCarriers");
        require(trackEntities, 0, "trackEntities");
        require(churnEntities, 0, "churnEntities");
        if (churnEntityType.isBlank()) {
            throw new IllegalArgumentException("churnEntityType must not be blank");
        }
    }

    private static void require(final int value, final int minimum, final String name) {
        if (value < minimum || value > MAX_COUNT) {
            throw new IllegalArgumentException(name + " must be in [" + minimum + ", " + MAX_COUNT + "], got " + value);
        }
    }

    /**
     * Returns the block bounds of one area, as {@code x0, z0, x1, z1}.
     *
     * <p>Index {@code areas} is legal on purpose: the churn profile needs one spare area it can load
     * and unload without touching the areas the other profiles keep alive.
     *
     * @param index area index, {@code 0} to {@code areas} inclusive
     * @return inclusive block bounds
     */
    int[] bounds(final int index) {
        final int originX = areaOrigin(this.areaStep, index)[0];
        final int originZ = areaOrigin(this.areaStep, index)[1];
        final int x0 = originX * 16;
        final int z0 = originZ * 16;
        return new int[] {x0, z0, (originX + this.areaChunks) * 16 - 1, (originZ + this.areaChunks) * 16 - 1};
    }

    private static int[] areaOrigin(final int step, final int index) {
        final int row = index / 2;
        final int column = index % 2;
        return new int[] {column * step, row * step};
    }

    /**
     * Returns the horizontal centre of one area.
     *
     * @param index area index
     * @return {@code x, z}
     */
    int[] centre(final int index) {
        final int[] bounds = bounds(index);
        return new int[] {(bounds[0] + bounds[2]) / 2, (bounds[1] + bounds[3]) / 2};
    }

    /**
     * Clamps a ring radius so a summon stays inside the force-loaded area.
     *
     * <p>An entity outside the tickets sits in an unloaded chunk and stops counting as load, which would
     * quietly shrink the profile while the plan still promises the count. Small areas therefore get
     * small rings instead of entities in the void.
     *
     * @param desired wanted radius in blocks
     * @return a radius that fits, at least two blocks
     */
    int ringRadius(final int desired) {
        return Math.max(2, Math.min(desired, this.areaChunks * 8 - 4));
    }

    /**
     * Builds the command that force-loads one area.
     *
     * @param index area index
     * @return console command
     */
    String forceLoadCommand(final int index) {
        final int[] bounds = bounds(index);
        return "forceload add " + bounds[0] + ' ' + bounds[1] + ' ' + bounds[2] + ' ' + bounds[3];
    }

    /**
     * Builds the command that drops the tickets of one area.
     *
     * @param index area index
     * @return console command
     */
    String unforceLoadCommand(final int index) {
        final int[] bounds = bounds(index);
        return "forceload remove " + bounds[0] + ' ' + bounds[1] + ' ' + bounds[2] + ' ' + bounds[3];
    }

    /**
     * Builds one summon command.
     *
     * @param x    block x
     * @param y    block y
     * @param z    block z
     * @param type entity id without the namespace
     * @param nbt  block of entity data including the braces, or an empty string
     * @return console command
     */
    static String summon(final int x, final int y, final int z, final String type, final String nbt) {
        return "summon minecraft:" + type + ' ' + x + ' ' + y + ' ' + z + (nbt.isEmpty() ? "" : ' ' + nbt);
    }

    /**
     * Lays entities out on a square grid inside one area.
     *
     * <p>The grid starts at the area centre so the same index always lands on the same block, which is
     * what makes two runs of one profile send the same commands.
     *
     * @param index    area index
     * @param count    how many entities
     * @param y        block y
     * @param type     entity id without the namespace
     * @param nbt      entity data including the braces, or an empty string
     * @param spacing  blocks between two neighbours
     * @return summon commands
     */
    List<String> summonGrid(
        final int index,
        final int count,
        final int y,
        final String type,
        final String nbt,
        final int spacing
    ) {
        if (count <= 0) {
            return List.of();
        }
        final int[] centre = centre(index);
        final int side = Math.max(1, (int) Math.ceil(Math.sqrt(count)));
        final List<String> commands = new ArrayList<>(count);
        for (int entity = 0; entity < count; ++entity) {
            final int dx = entity % side - side / 2;
            final int dz = entity / side % side - side / 2;
            commands.add(summon(centre[0] + dx * spacing, y, centre[1] + dz * spacing, type, nbt));
        }
        return List.copyOf(commands);
    }
}
