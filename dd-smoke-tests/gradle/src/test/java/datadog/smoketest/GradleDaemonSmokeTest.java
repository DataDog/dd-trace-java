package datadog.smoketest;

import datadog.trace.api.civisibility.config.TestFQN;
import datadog.trace.civisibility.CiVisibilityTableTestConverters;
import java.io.IOException;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import org.gradle.testkit.runner.BuildResult;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverterSources;

/**
 * Gradle Daemon smoke tests exercising Gradle 9.x / {@code latest} core scenarios.
 */
@TypeConverterSources(CiVisibilityTableTestConverters.class)
class GradleDaemonSmokeTest extends AbstractGradleDaemonSmokeTest {
  @TableTest({
      "scenario                 | gradleVersion | projectName                            "
      + "       | configurationCache | successExpected | flakyRetries | expectedTraces | "
      + "expectedCoverages",
      "succeed-new-latest       | latest        | test-succeed-new-instrumentation       "
      + "       | {false, true}      | true            | false        | 5              | 1 "
      + "               ",
      "succeed-multi-module-new | latest        | test-succeed-multi-module-new-"
      + "instrumentation | false              | true            | false        | 7         "
      + "     | 2                ",
      "succeed-multi-forks-new  | latest        | test-succeed-multi-forks-new-"
      + "instrumentation  | false              | true            | false        | 6        "
      + "      | 2                ",
      "skip-new                 | latest        | test-skip-new-instrumentation          "
      + "       | false              | true            | false        | 2              | 0 "
      + "               ",
      "failed-new               | latest        | test-failed-new-instrumentation        "
      + "       | false              | false           | false        | 4              | 0 "
      + "               ",
      "corrupted-config-new     | latest        | test-corrupted-config-new-"
      + "instrumentation     | false              | false           | false        | 1     "
      + "         | 0                ",
      "succeed-junit-5          | latest        | test-succeed-junit-5                   "
      + "       | false              | true            | false        | 5              | 1 "
      + "               ",
      "failed-flaky-retries     | latest        | test-failed-flaky-retries              "
      + "       | false              | false           | true         | 8              | 0 "
      + "               "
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
      "scenario       | gradleVersion | emptySelection | disableInstrumentation | "
      + "failAfterTests | configurationCache | expectedStatus | expectedTests",
      "empty-latest   | latest        | true           | false                  | false  "
      + "        | {false, true}      | skip           | 0            ",
      "nonempty       | latest        | false          | false                  | false  "
      + "        | false              | pass           | 2            ",
      "uninstrumented | latest        | false          | true                   | false  "
      + "        | false              | pass           | 0            ",
      "empty-failure  | latest        | true           | false                  | true   "
      + "        | false              | fail           | 0            "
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
      "scenario               | gradleVersion | projectName                         | "
      + "flakyTests                                                                        "
      + "                                                        | expectedOrder           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "             | eventsNumber",
      "junit4-ordering-9.2.1  | 9.2.1         | test-succeed-junit-4-class-ordering | "
      + "['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_"
      + "succeed_another', 'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke."
      + "TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedC:test_succeed_another', "
      + "'datadog.smoke.TestSucceedA:test_succeed_another', 'datadog.smoke.TestSucceedA:"
      + "test_succeed', 'datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke."
      + "TestSucceedB:test_succeed_another'] | 15          ",
      "junit4-ordering-9.3.0  | 9.3.0         | test-succeed-junit-4-class-ordering | "
      + "['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_"
      + "succeed_another', 'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke."
      + "TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedC:test_succeed_another', "
      + "'datadog.smoke.TestSucceedA:test_succeed_another', 'datadog.smoke.TestSucceedA:"
      + "test_succeed', 'datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke."
      + "TestSucceedB:test_succeed_another'] | 15          ",
      "junit4-ordering-latest | latest        | test-succeed-junit-4-class-ordering | "
      + "['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_"
      + "succeed_another', 'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke."
      + "TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedC:test_succeed_another', "
      + "'datadog.smoke.TestSucceedA:test_succeed_another', 'datadog.smoke.TestSucceedA:"
      + "test_succeed', 'datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke."
      + "TestSucceedB:test_succeed_another'] | 15          "
  })
  void testJunit4ClassOrdering(
      String gradleVersion,
      String projectName,
      List<TestFQN> flakyTests,
      List<TestFQN> expectedOrder,
      int eventsNumber
  ) throws IOException {
    runJunit4ClassOrdering(gradleVersion, projectName, flakyTests, expectedOrder, eventsNumber);
  }

  @TableTest({
    "scenario              | gradleVersion | configurationCache",
    "modular-werror-latest | latest        | {false, true}     "
  })
  void testModularWerror(String gradleVersion, boolean configurationCache) throws IOException {
    runModularWerrorTest(gradleVersion, configurationCache);
  }

  @TableTest({
    "scenario                  | testsSkipping | expectedReport",
    "duplicate-classes         | false         | no-skipping   ",
    "duplicate-classes-skipped | true          | skipping      "
  })
  void testDuplicateClassesInTwoModules(boolean testsSkipping, String expectedReport)
      throws IOException {
    // two submodules with a datadog.smoke.Shared class each, with different bytes
    String projectName = "test-succeed-duplicate-classes-new-instrumentation";
    String gradleVersion = resolveVersion("latest");
    givenGradleVersionIsCompatibleWithCurrentJvm(gradleVersion);
    givenGradleVersionIsSupportedByCurrentGradleTestKit(gradleVersion);
    givenGradleProjectFiles(projectName);
    givenGradleProjectProperties();
    ensureDependenciesDownloaded(gradleVersion);

    mockBackend.givenCodeCoverageReportUpload(true);
    mockBackend.givenTestsSkipping(testsSkipping);
    // the backend says the skipped test covers lines 9 and 10 of submodule B's copy
    mockBackend.givenSkippableTest(
        ":submodule-b:test",
        "datadog.smoke.TestB",
        "test_extra",
        Collections.singletonMap("submodule-b/src/main/java/datadog/smoke/Shared.java", bits(9, 10))
    );

    BuildResult buildResult = runGradleTests(gradleVersion, true, false);
    assertBuildSuccessful(buildResult);
    // one LCOV report with both copies of Shared.java under their own paths, with branch data
    verifyCoverageReports(
        projectName + "/" + expectedReport,
        mockBackend.waitForCoverageReports(1),
        Collections.singletonMap("ci_workspace_path", projectFolder.toRealPath().toString())
    );
  }

  private static BitSet bits(int... indices) {
    BitSet bitSet = new BitSet();
    for (int i : indices) {
      bitSet.set(i);
    }
    return bitSet;
  }
}
