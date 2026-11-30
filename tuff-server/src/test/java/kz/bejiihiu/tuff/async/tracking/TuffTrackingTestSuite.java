package kz.bejiihiu.tuff.async.tracking;

import org.junit.platform.suite.api.ConfigurationParameter;
import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

/**
 * Entry point for the entity tracking tests.
 *
 * <p>The server test task only runs classes that end with {@code TestSuite}, and the gates need a real
 * vanilla registry set to build item stacks and real packet classes, so this suite selects the
 * all-features environment the upstream registry tests use.
 */
@Suite(failIfNoTests = false)
@SuiteDisplayName("Tuff entity tracking tests")
@IncludeTags("AllFeatures")
@SelectClasses({SynchedEntityDataDirtyTest.class, TrackingPlannerTest.class, TrackingPlannerParityTest.class,
    TrackingSequenceTest.class, TrackingWiringTest.class})
@ConfigurationParameter(key = "TestSuite", value = "AllFeatures")
public class TuffTrackingTestSuite {
}
