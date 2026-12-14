package datadog.smoketest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.api.civisibility.CIConstants;
import datadog.trace.api.civisibility.config.TestFQN;
import datadog.trace.api.config.CiVisibilityConfig;
import datadog.trace.civisibility.CiVisibilityTableTestConverters;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.condition.DisabledIf;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverterSources;

@DisabledIf(
    value = "datadog.environment.JavaVirtualMachine#isIbm8",
    disabledReason = "IBM8 has flaky AES-GCM TLS failures when downloading Maven artifacts")
@TypeConverterSources(CiVisibilityTableTestConverters.class)
class MavenSurefireSmokeTest extends AbstractMavenSmokeTest {

  @TableTest({
    MAVEN_RUN_COLUMNS,
    "succeed-surefire-3.0.0-j8  | test_successful_maven_run_surefire_3_0_0          | 3.9.9                        | 5              | 1                 | true          | true          | false        | true           | []                                                               | 8                      ",
    "succeed-surefire-3.0.0-j17 | test_successful_maven_run_surefire_3_0_0          | latest                       | 5              | 1                 | true          | true          | false        | true           | []                                                               | 17                     ",
    "succeed-surefire-3.5.0-j8  | test_successful_maven_run_surefire_3_5_0          | 3.9.9                        | 5              | 1                 | true          | true          | false        | true           | []                                                               | 8                      ",
    "succeed-surefire-3.5.0-j17 | test_successful_maven_run_surefire_3_5_0          | latest                       | 5              | 1                 | true          | true          | false        | true           | []                                                               | 17                     ",
    "cucumber-suite-flaky       | test_maven_run_cucumber_suite_flaky_retries       | 3.9.9                        | 8              | 5                 | false         | false         | true         | false          | []                                                               | 17                     ",
    "succeed-junit-platform     | test_successful_maven_run_junit_platform_runner   | 3.9.9                        | 4              | 0                 | true          | false         | false        | false          | []                                                               | 8                      ",
    "succeed-junit4-inheritance | test_successful_maven_run_junit4_inheritance      | 3.9.9                        | 5              | 2                 | true          | false         | false        | false          | []                                                               | 8                      "
  })
  void testMavenRun(
      String projectName,
      String mavenVersion,
      int expectedEvents,
      int expectedCoverages,
      boolean expectSuccess,
      boolean testsSkipping,
      boolean flakyRetries,
      boolean jacocoCoverage,
      List<String> commandLineParams,
      int minSupportedJavaVersion)
      throws Exception {
    verifyMavenRun(
        projectName,
        mavenVersion,
        expectedEvents,
        expectedCoverages,
        expectSuccess,
        testsSkipping,
        flakyRetries,
        jacocoCoverage,
        commandLineParams,
        minSupportedJavaVersion);
  }

  @TableTest({
    "scenario                         | projectName                                              | mavenVersion | surefireVersion       | flakyTests                                                                                                                                | knownTests                                                                                                                                | expectedOrder                                                                                                                                                                                                                                                                              | eventsNumber",
    "junit4-provider                  | test_successful_maven_run_junit4_class_ordering          | 3.9.9        | 3.0.0                 | ['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke.TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedC:test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another'] | 15          ",
    "junit47-provider                 | test_successful_maven_run_junit4_class_ordering_parallel | 3.9.9        | 3.0.0                 | ['datadog.smoke.TestSucceedC:test_succeed']                                                                                               | ['datadog.smoke.TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedA:test_succeed']                                                    | ['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedA:test_succeed']                                                                                                                                                          | 12          ",
    "junit4-surefire-3.6.1            | test_successful_maven_run_junit4_class_ordering          | 3.9.9        | 3.6.1                 | ['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke.TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedC:test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another'] | 15          ",
    "junit4-parallel-surefire-3.6.1   | test_successful_maven_run_junit4_class_ordering_parallel | 3.9.9        | 3.6.1                 | ['datadog.smoke.TestSucceedC:test_succeed']                                                                                               | ['datadog.smoke.TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedA:test_succeed']                                                    | ['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedA:test_succeed']                                                                                                                                                          | 12          ",
    "junit4-provider-latest-surefire  | test_successful_maven_run_junit4_class_ordering          | 3.9.9        | latest-maven-surefire | ['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke.TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedC:test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another'] | 15          ",
    "junit47-provider-latest-surefire | test_successful_maven_run_junit4_class_ordering_parallel | 3.9.9        | latest-maven-surefire | ['datadog.smoke.TestSucceedC:test_succeed']                                                                                               | ['datadog.smoke.TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedA:test_succeed']                                                    | ['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedA:test_succeed']                                                                                                                                                          | 12          "
  })
  void testJunit4ClassOrdering(
      String projectName,
      String mavenVersion,
      String surefireVersion,
      List<TestFQN> flakyTests,
      List<TestFQN> knownTests,
      List<TestFQN> expectedOrder,
      int eventsNumber)
      throws Exception {
    surefireVersion =
        "latest-maven-surefire".equals(surefireVersion)
            ? getLatestMavenSurefireVersion()
            : surefireVersion;
    Map<String, String> additionalEnvVars = new HashMap<>();
    additionalEnvVars.put("SMOKE_TEST_SUREFIRE_VERSION", surefireVersion);

    givenWrapperPropertiesFile(mavenVersion);
    givenMavenProjectFiles(projectName);
    givenMavenDependenciesAreLoaded(projectName, mavenVersion, additionalEnvVars);

    for (TestFQN flakyTest : flakyTests) {
      mockBackend.givenFlakyTest(
          "Maven Smoke Tests Project maven-surefire-plugin default-test",
          flakyTest.getSuite(),
          flakyTest.getName());
    }

    mockBackend.givenKnownTests(true);
    for (TestFQN knownTest : knownTests) {
      mockBackend.givenKnownTest(
          "Maven Smoke Tests Project maven-surefire-plugin default-test",
          knownTest.getSuite(),
          knownTest.getName());
    }

    int exitCode =
        whenRunningMavenBuild(
            Collections.singletonMap(
                CiVisibilityConfig.CIVISIBILITY_TEST_ORDER, CIConstants.FAIL_FAST_TEST_ORDER),
            Collections.emptyList(),
            additionalEnvVars,
            true);
    assertEquals(0, exitCode);

    verifyTestOrder(mockBackend.waitForEvents(eventsNumber), expectedOrder);
  }
}
