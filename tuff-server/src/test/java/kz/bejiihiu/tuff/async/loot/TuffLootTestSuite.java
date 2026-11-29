package kz.bejiihiu.tuff.async.loot;

import org.junit.platform.suite.api.ConfigurationParameter;
import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

/**
 * Entry point for the loot unpack tests.
 *
 * <p>The server test task only runs classes that end with {@code TestSuite}, and the gates need a real
 * vanilla data pack - real loot tables, real registries, real components - so this suite selects the
 * all-features environment the upstream registry tests use.
 */
@Suite(failIfNoTests = false)
@SuiteDisplayName("Tuff loot unpack tests")
@IncludeTags("AllFeatures")
@SelectClasses({
    LootUnpackParityTest.class,
    LootUnpackRaceTest.class,
    LootTableScanTest.class,
    LootUnpackEventTest.class
})
@ConfigurationParameter(key = "TestSuite", value = "AllFeatures")
public class TuffLootTestSuite {
}
