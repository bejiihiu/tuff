package kz.bejiihiu.tuff.recipes;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The product hook of the recipe cache: the manager has to hand out the bounded check itself.
 *
 * <p>The parity and workload gates construct {@link CachedRecipeCheck} directly, so they stay green if
 * the patched {@code RecipeManager.createCheck} is reverted to vanilla's one-entry anonymous check.
 * This test calls the real factory a furnace calls and requires the shared check. The patch file is
 * asserted as well, because the applied tree is generated from it on the next {@code applyAllPatches}.
 */
@AllFeatures
@DisplayName("recipe check wiring")
class RecipeCheckWiringTest {

    @Test
    @DisplayName("RecipeManager.createCheck returns the bounded check")
    void theManagerHandsOutTheBoundedCheck() {
        final RecipeManager.CachedCheck<SingleRecipeInput, SmeltingRecipe> check =
            RecipeManager.createCheck(RecipeType.SMELTING);

        assertInstanceOf(CachedRecipeCheck.class, check,
            "the patched manager must return the shared bounded cache, not vanilla's one-entry check");
    }

    @Test
    @DisplayName("the patch file still replaces the factory body")
    void thePatchCarriesTheFactory() throws IOException, URISyntaxException {
        final Path features = serverDir().resolve("minecraft-patches").resolve("features");
        final Path patch;
        try (Stream<Path> files = Files.list(features)) {
            patch = files.filter(file -> file.getFileName().toString().startsWith("0018-Tuff-")).findFirst()
                .orElseThrow(() -> new AssertionError("the 0018 recipe cache patch is missing from " + features));
        }

        final List<String> lines = Files.readAllLines(patch);
        assertTrue(String.join("\n", lines).contains("new kz.bejiihiu.tuff.recipes.CachedRecipeCheck<>(type)"),
            "the factory hook must be in the patch");
    }

    private static Path serverDir() throws URISyntaxException {
        final Path classes = Path.of(
            RecipeCheckWiringTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()
        );
        // tuff-server/build/classes/java/test -> tuff-server
        return classes.getParent().getParent().getParent().getParent();
    }
}
