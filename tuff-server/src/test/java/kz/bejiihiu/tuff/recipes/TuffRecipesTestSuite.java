package kz.bejiihiu.tuff.recipes;

import org.junit.platform.suite.api.ConfigurationParameter;
import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

/**
 * Entry point for the recipe cache tests.
 *
 * <p>The server test task only runs classes that end with {@code TestSuite}, and the cache needs a real
 * vanilla datapack, so this suite selects the all-features environment the same way the upstream
 * registry tests do.
 */
@Suite(failIfNoTests = false)
@SuiteDisplayName("Tuff recipe cache tests")
@IncludeTags("AllFeatures")
@SelectClasses({RecipeCacheParityTest.class, RecipeCacheWorkloadTest.class, RecipeCheckWiringTest.class})
@ConfigurationParameter(key = "TestSuite", value = "AllFeatures")
public class TuffRecipesTestSuite {
}
