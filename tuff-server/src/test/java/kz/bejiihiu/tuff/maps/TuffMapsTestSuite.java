package kz.bejiihiu.tuff.maps;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

/**
 * Entry point for the map band colour tests.
 *
 * <p>The server test task only runs classes that end with {@code TestSuite}. These gates need no
 * environment at all - colours are static fields and the band loop is modelled in the harness - so the
 * suite is a plain selection and does not pull the all-features registry in.
 */
@Suite(failIfNoTests = false)
@SuiteDisplayName("Tuff map band colour tests")
@SelectClasses({
    MapColorTallyParityTest.class,
    MapBandParityTest.class,
    MapColorTallyCostTest.class,
    MapPatchContractTest.class
})
public class TuffMapsTestSuite {
}
