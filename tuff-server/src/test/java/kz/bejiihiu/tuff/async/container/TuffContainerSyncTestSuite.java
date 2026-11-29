package kz.bejiihiu.tuff.async.container;

import org.junit.platform.suite.api.ConfigurationParameter;
import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

/**
 * Entry point for the container slot diff tests.
 *
 * <p>The server test task only runs classes that end with {@code TestSuite}, and the gate needs a real
 * vanilla registry set to build stacks and encode payloads, so this suite selects the all-features
 * environment the upstream registry tests use.
 */
@Suite(failIfNoTests = false)
@SuiteDisplayName("Tuff container slot diff tests")
@IncludeTags("AllFeatures")
@SelectClasses({ContainerSlotDiffParityTest.class, ContainerSlotSyncSequenceTest.class, ContainerSlotSyncWiringTest.class})
@ConfigurationParameter(key = "TestSuite", value = "AllFeatures")
public class TuffContainerSyncTestSuite {
}
