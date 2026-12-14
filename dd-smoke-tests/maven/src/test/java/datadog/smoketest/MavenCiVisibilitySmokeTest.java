package datadog.smoketest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.api.config.CiVisibilityConfig;
import datadog.trace.api.config.DebuggerConfig;
import datadog.trace.api.config.GeneralConfig;
import datadog.trace.civisibility.CiVisibilityTableTestConverters;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverterSources;

@DisabledIf(
    value = "datadog.environment.JavaVirtualMachine#isIbm8",
    disabledReason = "IBM8 has flaky AES-GCM TLS failures when downloading Maven artifacts")
@TypeConverterSources(CiVisibilityTableTestConverters.class)
class MavenCiVisibilitySmokeTest extends AbstractMavenSmokeTest {

  @TableTest({
    "scenario                  | testsSkipping | expectedReport",
    "duplicate-classes         | false         | no-skipping   ",
    "duplicate-classes-skipped | true          | skipping      "
  })
  void testDuplicateClassesInTwoModules(boolean testsSkipping, String expectedReport)
      throws Exception {
    // two modules with a datadog.smoke.Shared class each, with different bytes
    String projectName = "test_successful_maven_run_duplicate_classes";
    String mavenVersion = "3.9.9";
    givenWrapperPropertiesFile(mavenVersion);
    givenMavenProjectFiles(projectName);
    givenMavenDependenciesAreLoaded(projectName, mavenVersion);

    mockBackend.givenCodeCoverageReportUpload(true);
    mockBackend.givenTestsSkipping(testsSkipping);
    // the backend says the skipped test covers lines 9 and 10 of module B's copy
    mockBackend.givenSkippableTest(
        "Module B maven-surefire-plugin default-test",
        "datadog.smoke.TestB",
        "test_extra",
        Collections.singletonMap("module-b/src/main/java/datadog/smoke/Shared.java", bits(9, 10)));

    int exitCode =
        whenRunningMavenBuild(
            Collections.singletonMap(
                CiVisibilityConfig.CIVISIBILITY_JACOCO_PLUGIN_VERSION, JACOCO_PLUGIN_VERSION),
            Collections.emptyList(),
            Collections.emptyMap(),
            true);
    assertEquals(0, exitCode);

    // one LCOV report with both copies of Shared.java under their own paths, with branch data
    List<datadog.trace.civisibility.CiVisibilityTestUtils.CoverageReport> reports =
        mockBackend.waitForCoverageReports(1);
    String realProjectHome = projectHome.toRealPath().toString();
    verifyCoverageReports(
        projectName + "/" + expectedReport,
        reports,
        Collections.singletonMap("ci_workspace_path", realProjectHome));
  }

  @TableTest({
    "scenario        | projectName                               | mavenVersion",
    "test-management | test_successful_maven_run_test_management | 3.9.9       "
  })
  void testTestManagement(String projectName, String mavenVersion) throws Exception {
    givenWrapperPropertiesFile(mavenVersion);
    givenMavenProjectFiles(projectName);
    givenMavenDependenciesAreLoaded(projectName, mavenVersion);

    mockBackend.givenTestManagement(true);
    mockBackend.givenAttemptToFixRetries(5);

    mockBackend.givenQuarantinedTests(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "datadog.smoke.TestFailed",
        "test_failed");

    mockBackend.givenDisabledTests(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "datadog.smoke.TestSucceeded",
        "test_succeeded");

    mockBackend.givenAttemptToFixTests(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "datadog.smoke.TestSucceeded",
        "test_another_succeeded");

    int exitCode =
        whenRunningMavenBuild(
            Collections.emptyMap(), Collections.emptyList(), Collections.emptyMap(), true);
    assertEquals(0, exitCode);

    verifyEventsAndCoverages(
        projectName,
        "maven",
        mavenVersion,
        mockBackend.waitForEvents(11),
        mockBackend.waitForCoverages(3));
  }

  @TableTest({
    "scenario                  | projectName                                         | mavenVersion",
    "child-service-propagation | test_successful_maven_run_child_service_propagation | 3.9.9       "
  })
  void testServiceNamePropagation(String projectName, String mavenVersion) throws Exception {
    givenWrapperPropertiesFile(mavenVersion);
    givenMavenProjectFiles(projectName);
    givenMavenDependenciesAreLoaded(projectName, mavenVersion);

    int exitCode =
        whenRunningMavenBuild(
            Collections.emptyMap(), Collections.emptyList(), Collections.emptyMap(), false);
    assertEquals(0, exitCode);

    List<String> additionalDynamicPaths = Collections.singletonList("content.service");
    verifyEventsAndCoverages(
        projectName,
        "maven",
        mavenVersion,
        mockBackend.waitForEvents(5),
        mockBackend.waitForCoverages(1),
        additionalDynamicPaths);
  }

  @TableTest({
    "scenario           | projectName                          | mavenVersion",
    "failed-test-replay | test_failed_maven_failed_test_replay | 3.9.9       "
  })
  // Exception Replay is disabled by default on JDK8 due to JVM bug
  @EnabledForJreRange(min = JRE.JAVA_11)
  void testFailedTestReplay(String projectName, String mavenVersion) throws Exception {
    givenWrapperPropertiesFile(mavenVersion);
    givenMavenProjectFiles(projectName);
    givenMavenDependenciesAreLoaded(projectName, mavenVersion);

    mockBackend.givenFlakyRetries(true);
    mockBackend.givenFlakyTest(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "com.example.TestFailed",
        "test_failed");
    mockBackend.givenFailedTestReplay(true);

    Map<String, String> agentArgs = new HashMap<>();
    agentArgs.put(CiVisibilityConfig.CIVISIBILITY_FLAKY_RETRY_COUNT, "3");
    agentArgs.put(GeneralConfig.AGENTLESS_LOG_SUBMISSION_URL, mockBackend.getIntakeUrl());
    agentArgs.put(DebuggerConfig.DYNAMIC_INSTRUMENTATION_UPLOAD_FLUSH_INTERVAL, "999999");

    int exitCode =
        whenRunningMavenBuild(agentArgs, Collections.emptyList(), Collections.emptyMap(), true);
    assertEquals(1, exitCode);

    List<String> additionalDynamicTags =
        Arrays.asList(
            "content.meta.['_dd.debug.error.3.snapshot_id']",
            "content.meta.['_dd.debug.error.exception_id']");
    verifyEventsAndCoverages(
        projectName,
        "maven",
        mavenVersion,
        mockBackend.waitForEvents(7),
        mockBackend.waitForCoverages(0),
        additionalDynamicTags);
    verifySnapshots(mockBackend.waitForLogs(2), 2);
  }
}
