package kz.bejiihiu.tuff.async.paths;

import org.junit.platform.suite.api.ConfigurationParameter;
import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

/**
 * Entry point for the pathfinding tests.
 *
 * <p>The server test task only runs classes that end with {@code TestSuite}. These gates need real
 * block states and a real palette factory, so this suite selects the all-features environment the
 * registry tests use.
 */
@Suite(failIfNoTests = false)
@SuiteDisplayName("Tuff pathfinding tests")
@IncludeTags("AllFeatures")
@SelectClasses({SectionSnapshotCacheTest.class, PathfindingMetricsTest.class, PathSearchParityTest.class, PathfindingWiringTest.class})
@ConfigurationParameter(key = "TestSuite", value = "AllFeatures")
public class TuffPathfindingTestSuite {
}
