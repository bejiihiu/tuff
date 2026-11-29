package kz.bejiihiu.tuff.async.loot;

import org.junit.jupiter.api.Tag;
import org.junit.platform.suite.api.ConfigurationParameter;
import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

/**
 * Entry point for the loot unpack soak gate.
 *
 * <p>The server test task forks every test class, so this suite is what gives the ten thousand seeded
 * cases a JVM of their own: one long run, one environment, one engine. It is a normal suite - the
 * default test task discovers it and runs it, it is not excluded by a tag - and it can be run alone:
 *
 * <pre>
 * gradlew :tuff-server:test --init-script &lt;narrow&gt; -PtuffSuites=kz.bejiihiu.tuff.async.loot.TuffLootSoakTestSuite
 * </pre>
 */
@Suite(failIfNoTests = false)
@SuiteDisplayName("Tuff loot unpack soak")
@Tag("Soak")
@IncludeTags("AllFeatures")
@SelectClasses(LootUnpackSoakTest.class)
@ConfigurationParameter(key = "TestSuite", value = "AllFeatures")
public class TuffLootSoakTestSuite {
}
