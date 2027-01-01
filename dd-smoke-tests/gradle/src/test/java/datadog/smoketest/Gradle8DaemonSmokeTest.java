package datadog.smoketest;

import java.io.IOException;
import org.tabletest.junit.TableTest;

/**
 * Gradle Daemon smoke tests exercising the Gradle 8.x compatibility matrix.
 */
class Gradle8DaemonSmokeTest extends AbstractGradleDaemonSmokeTest {
  @TableTest({
      "scenario             | gradleVersion | projectName                      | "
      + "configurationCache | successExpected | flakyRetries | expectedTraces | "
      + "expectedCoverages",
      "succeed-new-8.3      | 8.3           | test-succeed-new-instrumentation | {false, "
      + "true}      | true            | false        | 5              | 1                ",
      "succeed-new-8.9      | 8.9           | test-succeed-new-instrumentation | {false, "
      + "true}      | true            | false        | 5              | 1                ",
      "succeed-new-latest-8 | latest-8      | test-succeed-new-instrumentation | {false, "
      + "true}      | true            | false        | 5              | 1                "
  })
  void testNew(
      String gradleVersion,
      String projectName,
      boolean configurationCache,
      boolean successExpected,
      boolean flakyRetries,
      int expectedTraces,
      int expectedCoverages
  ) throws IOException {
    runGradleTest(
        gradleVersion,
        projectName,
        configurationCache,
        successExpected,
        flakyRetries,
        expectedTraces,
        expectedCoverages
    );
  }

  @TableTest({
      "scenario  | gradleVersion | emptySelection | disableInstrumentation | "
      + "failAfterTests | configurationCache | expectedStatus | expectedTests",
      "empty-8.3 | 8.3           | true           | false                  | false       "
      + "   | false              | skip           | 0            "
  })
  void testEmptyTestExecution(
      String gradleVersion,
      boolean emptySelection,
      boolean disableInstrumentation,
      boolean failAfterTests,
      boolean configurationCache,
      String expectedStatus,
      int expectedTests
  ) throws IOException {
    runEmptyTestExecution(
        gradleVersion,
        emptySelection,
        disableInstrumentation,
        failAfterTests,
        configurationCache,
        expectedStatus,
        expectedTests
    );
  }

  @TableTest({
    "scenario           | gradleVersion | configurationCache",
    "modular-werror-8.3 | 8.3           | {false, true}     "
  })
  void testModularWerror(String gradleVersion, boolean configurationCache) throws IOException {
    runModularWerrorTest(gradleVersion, configurationCache);
  }

  @TableTest({
    "scenario       | gradleVersion | verificationEnabled",
    "modern-default | 8.3           | false              ",
    "modern-enabled | 8.3           | true               "
  })
  void testInjectedDependencyVerification(String gradleVersion, boolean verificationEnabled)
      throws IOException {
    runInjectedDependencyVerification(gradleVersion, verificationEnabled);
  }
}
