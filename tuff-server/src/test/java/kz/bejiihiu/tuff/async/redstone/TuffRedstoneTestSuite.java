package kz.bejiihiu.tuff.async.redstone;

import org.junit.platform.suite.api.ConfigurationParameter;
import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

/**
 * Entry point for the redstone gates.
 *
 * <p>The server test task only runs classes that end with {@code TestSuite}. These gates need real block
 * states and a real registry, so the suite selects the all-features environment the registry tests use.
 */
@Suite(failIfNoTests = false)
@SuiteDisplayName("Tuff redstone tests")
@IncludeTags("AllFeatures")
@SelectClasses({
    RedstonePhysicsGateTest.class,
    RedstoneOwnershipCountersTest.class,
    RedstoneCascadeMemoTest.class,
    WireCircuitParityTest.class,
    RedstoneWiringTest.class
})
@ConfigurationParameter(key = "TestSuite", value = "AllFeatures")
public class TuffRedstoneTestSuite {
}
