package kz.bejiihiu.tuff.compute.relief.api;

import org.junit.platform.suite.api.SelectPackages;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

/**
 * Entry point for the plugin relief API tests. The server test task only runs classes that end with
 * {@code TestSuite}, so this suite is what pulls the plain JUnit tests in the package in.
 */
@Suite(failIfNoTests = false)
@SuiteDisplayName("Tuff plugin relief API tests")
@SelectPackages("kz.bejiihiu.tuff.compute.relief.api")
public class TuffReliefApiTestSuite {
}
