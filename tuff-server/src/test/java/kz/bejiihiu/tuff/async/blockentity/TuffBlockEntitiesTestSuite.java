package kz.bejiihiu.tuff.async.blockentity;

import org.junit.platform.suite.api.ConfigurationParameter;
import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

/**
 * Entry point for the hopper park tests.
 *
 * <p>The server test task only runs classes that end with {@code TestSuite}. These gates need real
 * block states, real block entities and the vanilla stacks, so this suite selects the all-features
 * environment the registry tests use.
 */
@Suite(failIfNoTests = false)
@SuiteDisplayName("Tuff block entity tests")
@IncludeTags("AllFeatures")
@SelectClasses({HopperParkParityTest.class, HopperParkGuardTest.class, HopperClusterParityTest.class, HopperClusterDupeTest.class, HopperClusterReliefTest.class, HopperClusterWiringTest.class})
@ConfigurationParameter(key = "TestSuite", value = "AllFeatures")
public class TuffBlockEntitiesTestSuite {
}
