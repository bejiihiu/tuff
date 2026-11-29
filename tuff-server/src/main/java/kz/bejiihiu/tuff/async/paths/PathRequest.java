package kz.bejiihiu.tuff.async.paths;

import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.Path;
import org.jspecify.annotations.Nullable;

/**
 * One path request, as the navigation hands it over.
 *
 * <p>Everything the bridge needs to decide whether the search may leave the region, captured in one
 * value so the call site in the navigation stays a single line.
 *
 * @param navigation                 navigation that asked for the path
 * @param mob                        mob the path is for
 * @param level                      level the mob is in
 * @param targets                    positions the search is trying to reach
 * @param origin                     centre of the search cube
 * @param radius                     half size of the search cube
 * @param reachRange                 distance at which a target counts as reached
 * @param maxPathLength              longest path the search may build
 * @param maxVisitedNodesMultiplier  multiplier of the finder's node budget
 * @param tick                       tick of the navigation that asked
 * @param captureDebug               whether the resulting path should carry debug data
 * @param currentPath                path the mob is following right now, if any
 */
public record PathRequest(
    PathNavigation navigation,
    Mob mob,
    Level level,
    Set<BlockPos> targets,
    BlockPos origin,
    int radius,
    int reachRange,
    float maxPathLength,
    float maxVisitedNodesMultiplier,
    int tick,
    boolean captureDebug,
    @Nullable Path currentPath
) {
}
