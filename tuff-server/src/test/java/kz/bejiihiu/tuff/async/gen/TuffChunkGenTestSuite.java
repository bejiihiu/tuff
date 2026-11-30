package kz.bejiihiu.tuff.async.gen;

import org.junit.platform.suite.api.SelectPackages;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

/**
 * Entry point for the chunk generation rental tests. The server test task only runs classes that end
 * with {@code TestSuite}, so this suite is what pulls the package in.
 */
@Suite(failIfNoTests = false)
@SuiteDisplayName("Tuff chunk generation rental tests")
@SelectPackages("kz.bejiihiu.tuff.async.gen")
public class TuffChunkGenTestSuite {
}
