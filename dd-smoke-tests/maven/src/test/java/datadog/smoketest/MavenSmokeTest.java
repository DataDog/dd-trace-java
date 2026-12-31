package datadog.smoketest;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singleton;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static java.util.Collections.unmodifiableSet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import datadog.environment.JavaVirtualMachine;
import datadog.trace.api.civisibility.CIConstants;
import datadog.trace.api.civisibility.config.TestFQN;
import datadog.trace.api.config.CiVisibilityConfig;
import datadog.trace.api.config.DebuggerConfig;
import datadog.trace.api.config.GeneralConfig;
import datadog.trace.civisibility.CiVisibilitySmokeTest;
import datadog.trace.civisibility.CiVisibilityTableTestConverters;
import datadog.trace.util.ComparableVersion;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;
import org.apache.maven.wrapper.Downloader;
import org.apache.maven.wrapper.HashAlgorithmVerifier;
import org.apache.maven.wrapper.Installer;
import org.apache.maven.wrapper.MavenWrapperMain;
import org.apache.maven.wrapper.PathAssembler;
import org.apache.maven.wrapper.WrapperConfiguration;
import org.apache.maven.wrapper.WrapperExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverterSources;

@DisabledIf(
    value = "disabledOnIbm8",
    disabledReason = "IBM8 has flaky AES-GCM TLS failures when downloading Maven artifacts"
)
@Execution(ExecutionMode.CONCURRENT)
@TypeConverterSources(CiVisibilityTableTestConverters.class)
class MavenSmokeTest extends CiVisibilitySmokeTest {
  private static final Logger LOGGER = LoggerFactory.getLogger(MavenSmokeTest.class);
  private static final Properties LATEST_TOOL_VERSIONS = loadLatestToolVersions();
  private static final String LATEST_MAVEN_VERSION = getLatestMavenVersion();
  private static final String LATEST_MAVEN_SUREFIRE_VERSION = getLatestMavenSurefireVersion();
  private static final Set<String> PINNED_CLASS_ORDERING_SUREFIRE_VERSIONS =
      unmodifiableSet(new HashSet<>(asList("3.0.0", "3.6.1")));
  private static final ComparableVersion MAVEN_3_9_0 = new ComparableVersion("3.9.0");
  private static final String TEST_SERVICE_NAME = "test-maven-service";
  private static final int PROCESS_TIMEOUT_SECS = 120;
  private static final int PROCESS_TERMINATION_TIMEOUT_SECS = 10;
  private static final int WRAPPER_CONNECT_TIMEOUT_MILLIS = 30_000;
  private static final int WRAPPER_READ_TIMEOUT_MILLIS = 30_000;
  private static final int WRAPPER_DOWNLOAD_TIMEOUT_SECS = 60;
  private static final int DEPENDENCIES_DOWNLOAD_RETRIES = 5;
  private static final long RETRY_BACKOFF_MILLIS = 1_000L;
  private static final ConcurrentHashMap<String, Object> WRAPPER_INSTALL_LOCKS =
      new ConcurrentHashMap<>();
  private static final Set<String> INSTALLED_WRAPPERS = ConcurrentHashMap.newKeySet();
  // Maven 3.9+ supports cross-process local repository locking via file-lock (shared read lock).
  // Older Maven versions (3.5.4-3.8.8) lack local repository locking and run exclusively under the
  // write lock so cold-cache runs cannot corrupt shared artifacts in ~/.m2/repository.
  private static final ReadWriteLock MAVEN_REPO_LOCK = new ReentrantReadWriteLock(true);

  public static boolean disabledOnIbm8() {
    return JavaVirtualMachine.isIbm8();
  }

  @TempDir
  Path projectHome;
  private MockBackend mockBackend;

  @BeforeEach
  void setUpMockBackend() {
    assumeFalse(JavaVirtualMachine.isJavaVersion(27), "JDK 27 TODO: address failing test");
    assumeFalse(JavaVirtualMachine.isJavaVersion(28), "TODO(JDK-28-EA): address failing test");
    mockBackend = new MockBackend();
  }

  @AfterEach
  void tearDown() throws Exception {
    try {
      reportJvmCrashLogs(projectHome);
    } finally {
      if (mockBackend != null) {
        mockBackend.close();
      }
    }
  }

  @TableTest({
      "scenario                   | projectName                                       | "
      + "mavenVersion                 | expectedEvents | expectedCoverages | expectSuccess "
      + "| testsSkipping | flakyRetries | jacocoCoverage | commandLineParams               "
      + "                                 | minSupportedJavaVersion",
      "succeed-base               | test_successful_maven_run                         | "
      + "{3.5.4, 3.6.3, 3.8.8, 3.9.9} | 5              | 1                 | true          "
      + "| true          | false        | true           | []                              "
      + "                                 | 8                      ",
      "succeed-surefire-3.0.0-j8  | test_successful_maven_run_surefire_3_0_0          | "
      + "3.9.9                        | 5              | 1                 | true          "
      + "| true          | false        | true           | []                              "
      + "                                 | 8                      ",
      "succeed-surefire-3.0.0-j17 | test_successful_maven_run_surefire_3_0_0          | "
      + "latest                       | 5              | 1                 | true          "
      + "| true          | false        | true           | []                              "
      + "                                 | 17                     ",
      "succeed-surefire-3.5.0-j8  | test_successful_maven_run_surefire_3_5_0          | "
      + "3.9.9                        | 5              | 1                 | true          "
      + "| true          | false        | true           | []                              "
      + "                                 | 8                      ",
      "succeed-surefire-3.5.0-j17 | test_successful_maven_run_surefire_3_5_0          | "
      + "latest                       | 5              | 1                 | true          "
      + "| true          | false        | true           | []                              "
      + "                                 | 17                     ",
      "succeed-builtin-coverage   | test_successful_maven_run_builtin_coverage        | "
      + "3.9.9                        | 5              | 1                 | true          "
      + "| true          | false        | false          | []                              "
      + "                                 | 8                      ",
      "succeed-jacoco-argline     | test_successful_maven_run_with_jacoco_and_argline | "
      + "3.9.9                        | 5              | 1                 | true          "
      + "| true          | false        | true           | []                              "
      + "                                 | 8                      ",
      "succeed-cucumber           | test_successful_maven_run_with_cucumber           | "
      + "3.9.9                        | 4              | 1                 | true          "
      + "| false         | false        | true           | []                              "
      + "                                 | 8                      ",
      "failed-flaky-retries       | test_failed_maven_run_flaky_retries               | "
      + "3.9.9                        | 8              | 5                 | false         "
      + "| false         | true         | true           | []                              "
      + "                                 | 8                      ",
      "cucumber-suite-flaky       | test_maven_run_cucumber_suite_flaky_retries       | "
      + "3.9.9                        | 8              | 5                 | false         "
      + "| false         | true         | false          | []                              "
      + "                                 | 17                     ",
      "succeed-junit-platform     | test_successful_maven_run_junit_platform_runner   | "
      + "3.9.9                        | 4              | 0                 | true          "
      + "| false         | false        | false          | []                              "
      + "                                 | 8                      ",
      "succeed-arg-line-property  | test_successful_maven_run_with_arg_line_property  | "
      + "3.9.9                        | 4              | 0                 | true          "
      + "| false         | false        | false          | [\"-DargLine='-Dmy-custom-"
      + "property=provided-via-command-line'\"] | 8                      ",
      "succeed-junit4-inheritance | test_successful_maven_run_junit4_inheritance      | "
      + "3.9.9                        | 5              | 2                 | true          "
      + "| false         | false        | false          | []                              "
      + "                                 | 8                      ",
      "succeed-multi-forks-j8     | test_successful_maven_run_multiple_forks          | "
      + "3.9.9                        | 5              | 1                 | true          "
      + "| true          | false        | true           | []                              "
      + "                                 | 8                      ",
      "succeed-multi-forks-j17    | test_successful_maven_run_multiple_forks          | "
      + "latest                       | 5              | 1                 | true          "
      + "| true          | false        | true           | []                              "
      + "                                 | 17                     "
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
      int minSupportedJavaVersion
  ) throws Exception {
    mavenVersion = resolveLatestMaven(mavenVersion);
    System.out.println("Starting: " + projectName + " " + mavenVersion);
    assumeTrue(
        JavaVirtualMachine.isJavaVersionAtLeast(minSupportedJavaVersion),
        "Current JVM is not compatible with minimum required version " + minSupportedJavaVersion
    );

    givenWrapperPropertiesFile(mavenVersion);
    givenMavenProjectFiles(projectName);

    mockBackend.givenFlakyRetries(flakyRetries);
    mockBackend.givenFlakyTest(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "datadog.smoke.TestFailed",
        "test_failed"
    );
    // cucumber.junit-platform.naming-strategy=long
    mockBackend.givenFlakyTest(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "classpath:datadog/smoke/basic_arithmetic.feature:Basic Arithmetic",
        "Basic Arithmetic - Addition"
    );

    mockBackend.givenTestsSkipping(testsSkipping);
    mockBackend.givenSkippableTest(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "datadog.smoke.TestSucceed",
        "test_to_skip_with_itr",
        singletonMap("src/main/java/datadog/smoke/Calculator.java", bits(9))
    );

    mockBackend.givenImpactedTestsDetection(true);

    boolean coverageReportExpected = jacocoCoverage
        && CiVisibilitySmokeTest.class
      .getClassLoader()
      .getResource(projectName + "/coverage_report_event.ftl") != null;
    if (coverageReportExpected) {
      mockBackend.givenCodeCoverageReportUpload(true);
    }

    Map<String, String> agentArgs = jacocoCoverage
        ? singletonMap(CiVisibilityConfig.CIVISIBILITY_JACOCO_PLUGIN_VERSION, JACOCO_PLUGIN_VERSION)
        : emptyMap();
    int exitCode =
        whenRunningMavenBuild(mavenVersion, agentArgs, commandLineParams, emptyMap(), true);

    if (expectSuccess) {
      assertEquals(0, exitCode);
    } else {
      assertNotEquals(0, exitCode);
    }

    verifyEventsAndCoverages(
        projectName,
        "maven",
        mavenVersion,
        mockBackend.waitForEvents(expectedEvents),
        mockBackend.waitForCoverages(expectedCoverages)
    );
    verifyTelemetryMetrics(
        mockBackend.getAllReceivedTelemetryMetrics(),
        mockBackend.getAllReceivedTelemetryDistributions(),
        expectedEvents
    );

    if (coverageReportExpected) {
      List<datadog.trace.civisibility.CiVisibilityTestUtils.CoverageReport> reports =
          mockBackend.waitForCoverageReports(1);
      String realProjectHome = projectHome.toRealPath().toString();
      verifyCoverageReports(
          projectName,
          reports,
          singletonMap("ci_workspace_path", realProjectHome)
      );
    }
  }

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

    mockBackend.givenCodeCoverageReportUpload(true);
    mockBackend.givenTestsSkipping(testsSkipping);
    // the backend says the skipped test covers lines 9 and 10 of module B's copy
    mockBackend.givenSkippableTest(
        "Module B maven-surefire-plugin default-test",
        "datadog.smoke.TestB",
        "test_extra",
        singletonMap("module-b/src/main/java/datadog/smoke/Shared.java", bits(9, 10))
    );

    int exitCode = whenRunningMavenBuild(
        mavenVersion,
        singletonMap(CiVisibilityConfig.CIVISIBILITY_JACOCO_PLUGIN_VERSION, JACOCO_PLUGIN_VERSION),
        emptyList(),
        emptyMap(),
        true
    );
    assertEquals(0, exitCode);
    // one LCOV report with both copies of Shared.java under their own paths, with branch data
    List<datadog.trace.civisibility.CiVisibilityTestUtils.CoverageReport> reports =
        mockBackend.waitForCoverageReports(1);
    String realProjectHome = projectHome.toRealPath().toString();
    verifyCoverageReports(
        projectName + "/" + expectedReport,
        reports,
        singletonMap("ci_workspace_path", realProjectHome)
    );
  }

  @TableTest({
    "scenario        | projectName                               | mavenVersion",
    "test-management | test_successful_maven_run_test_management | 3.9.9       "
  })
  void testTestManagement(String projectName, String mavenVersion) throws Exception {
    givenWrapperPropertiesFile(mavenVersion);
    givenMavenProjectFiles(projectName);

    mockBackend.givenTestManagement(true);
    mockBackend.givenAttemptToFixRetries(5);

    mockBackend.givenQuarantinedTests(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "datadog.smoke.TestFailed",
        "test_failed"
    );

    mockBackend.givenDisabledTests(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "datadog.smoke.TestSucceeded",
        "test_succeeded"
    );

    mockBackend.givenAttemptToFixTests(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "datadog.smoke.TestSucceeded",
        "test_another_succeeded"
    );

    int exitCode = whenRunningMavenBuild(mavenVersion, emptyMap(), emptyList(), emptyMap(), true);
    assertEquals(0, exitCode);

    verifyEventsAndCoverages(
        projectName,
        "maven",
        mavenVersion,
        mockBackend.waitForEvents(11),
        mockBackend.waitForCoverages(3)
    );
  }

  @TableTest({
      "scenario                         | projectName                                    "
      + "          | mavenVersion | surefireVersion       | flakyTests                     "
      + "                                                                                  "
      + "                         | knownTests                                             "
      + "                                                                                  "
      + " | expectedOrder                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                        | eventsNumber",
      "junit4-provider                  | test_successful_maven_run_junit4_class_"
      + "ordering          | 3.9.9        | 3.0.0                 | ['datadog.smoke."
      + "TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another', "
      + "'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke.TestSucceedB:test_"
      + "succeed', 'datadog.smoke.TestSucceedB:test_succeed_another', 'datadog.smoke."
      + "TestSucceedA:test_succeed'] | ['datadog.smoke.TestSucceedC:test_succeed', "
      + "'datadog.smoke.TestSucceedC:test_succeed_another', 'datadog.smoke.TestSucceedA:"
      + "test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed', 'datadog.smoke."
      + "TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another'] | "
      + "15          ",
      "junit47-provider                 | test_successful_maven_run_junit4_class_"
      + "ordering_parallel | 3.9.9        | 3.0.0                 | ['datadog.smoke."
      + "TestSucceedC:test_succeed']                                                       "
      + "                                        | ['datadog.smoke.TestSucceedC:test_"
      + "succeed', 'datadog.smoke.TestSucceedA:test_succeed']                              "
      + "                      | ['datadog.smoke.TestSucceedB:test_succeed', 'datadog."
      + "smoke.TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedA:test_succeed']      "
      + "                                                                                  "
      + "                                                                  | 12          ",
      "junit4-surefire-3.6.1            | test_successful_maven_run_junit4_class_"
      + "ordering          | 3.9.9        | 3.6.1                 | ['datadog.smoke."
      + "TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another', "
      + "'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke.TestSucceedB:test_"
      + "succeed', 'datadog.smoke.TestSucceedB:test_succeed_another', 'datadog.smoke."
      + "TestSucceedA:test_succeed'] | ['datadog.smoke.TestSucceedC:test_succeed', "
      + "'datadog.smoke.TestSucceedC:test_succeed_another', 'datadog.smoke.TestSucceedA:"
      + "test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed', 'datadog.smoke."
      + "TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another'] | "
      + "15          ",
      "junit4-parallel-surefire-3.6.1   | test_successful_maven_run_junit4_class_"
      + "ordering_parallel | 3.9.9        | 3.6.1                 | ['datadog.smoke."
      + "TestSucceedC:test_succeed']                                                       "
      + "                                        | ['datadog.smoke.TestSucceedC:test_"
      + "succeed', 'datadog.smoke.TestSucceedA:test_succeed']                              "
      + "                      | ['datadog.smoke.TestSucceedB:test_succeed', 'datadog."
      + "smoke.TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedA:test_succeed']      "
      + "                                                                                  "
      + "                                                                  | 12          ",
      "junit4-provider-latest-surefire  | test_successful_maven_run_junit4_class_"
      + "ordering          | 3.9.9        | latest-maven-surefire | ['datadog.smoke."
      + "TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another', "
      + "'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke.TestSucceedB:test_"
      + "succeed', 'datadog.smoke.TestSucceedB:test_succeed_another', 'datadog.smoke."
      + "TestSucceedA:test_succeed'] | ['datadog.smoke.TestSucceedC:test_succeed', "
      + "'datadog.smoke.TestSucceedC:test_succeed_another', 'datadog.smoke.TestSucceedA:"
      + "test_succeed_another', 'datadog.smoke.TestSucceedA:test_succeed', 'datadog.smoke."
      + "TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_succeed_another'] | "
      + "15          ",
      "junit47-provider-latest-surefire | test_successful_maven_run_junit4_class_"
      + "ordering_parallel | 3.9.9        | latest-maven-surefire | ['datadog.smoke."
      + "TestSucceedC:test_succeed']                                                       "
      + "                                        | ['datadog.smoke.TestSucceedC:test_"
      + "succeed', 'datadog.smoke.TestSucceedA:test_succeed']                              "
      + "                      | ['datadog.smoke.TestSucceedB:test_succeed', 'datadog."
      + "smoke.TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedA:test_succeed']      "
      + "                                                                                  "
      + "                                                                  | 12          "
  })
  void testJunit4ClassOrdering(
      String projectName,
      String mavenVersion,
      String surefireVersion,
      List<TestFQN> flakyTests,
      List<TestFQN> knownTests,
      List<TestFQN> expectedOrder,
      int eventsNumber
  ) throws Exception {
    if ("latest-maven-surefire".equals(surefireVersion)) {
      surefireVersion = LATEST_MAVEN_SUREFIRE_VERSION;
      assumeFalse(
          PINNED_CLASS_ORDERING_SUREFIRE_VERSIONS.contains(surefireVersion),
          "Latest Maven Surefire version " + surefireVersion + " is already covered by a pinned test case"
      );
    }
    Map<String, String> additionalEnvVars = new HashMap<>();
    additionalEnvVars.put("SMOKE_TEST_SUREFIRE_VERSION", surefireVersion);

    givenWrapperPropertiesFile(mavenVersion);
    givenMavenProjectFiles(projectName);

    for (TestFQN flakyTest : flakyTests) {
      mockBackend.givenFlakyTest(
          "Maven Smoke Tests Project maven-surefire-plugin default-test",
          flakyTest.getSuite(),
          flakyTest.getName()
      );
    }

    mockBackend.givenKnownTests(true);
    for (TestFQN knownTest : knownTests) {
      mockBackend.givenKnownTest(
          "Maven Smoke Tests Project maven-surefire-plugin default-test",
          knownTest.getSuite(),
          knownTest.getName()
      );
    }

    int exitCode = whenRunningMavenBuild(
        mavenVersion,
        singletonMap(CiVisibilityConfig.CIVISIBILITY_TEST_ORDER, CIConstants.FAIL_FAST_TEST_ORDER),
        emptyList(),
        additionalEnvVars,
        true
    );
    assertEquals(0, exitCode);

    verifyTestOrder(mockBackend.waitForEvents(eventsNumber), expectedOrder);
  }

  @TableTest({
      "scenario                  | projectName                                         | "
      + "mavenVersion",
      "child-service-propagation | test_successful_maven_run_child_service_propagation | "
      + "3.9.9       "
  })
  void testServiceNamePropagation(String projectName, String mavenVersion) throws Exception {
    givenWrapperPropertiesFile(mavenVersion);
    givenMavenProjectFiles(projectName);

    int exitCode = whenRunningMavenBuild(mavenVersion, emptyMap(), emptyList(), emptyMap(), false);
    assertEquals(0, exitCode);

    List<String> additionalDynamicPaths = singletonList("content.service");
    verifyEventsAndCoverages(
        projectName,
        "maven",
        mavenVersion,
        mockBackend.waitForEvents(5),
        mockBackend.waitForCoverages(1),
        additionalDynamicPaths
    );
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

    mockBackend.givenFlakyRetries(true);
    mockBackend.givenFlakyTest(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "com.example.TestFailed",
        "test_failed"
    );
    mockBackend.givenFailedTestReplay(true);

    Map<String, String> agentArgs = new HashMap<>();
    agentArgs.put(CiVisibilityConfig.CIVISIBILITY_FLAKY_RETRY_COUNT, "3");
    agentArgs.put(GeneralConfig.AGENTLESS_LOG_SUBMISSION_URL, mockBackend.getIntakeUrl());
    agentArgs.put(DebuggerConfig.DYNAMIC_INSTRUMENTATION_UPLOAD_FLUSH_INTERVAL, "999999");

    int exitCode = whenRunningMavenBuild(mavenVersion, agentArgs, emptyList(), emptyMap(), true);
    assertEquals(1, exitCode);

    List<String> additionalDynamicTags = asList(
        "content.meta.['_dd.debug.error.3.snapshot_id']",
        "content.meta.['_dd.debug.error.exception_id']"
    );
    verifyEventsAndCoverages(
        projectName,
        "maven",
        mavenVersion,
        mockBackend.waitForEvents(7),
        mockBackend.waitForCoverages(0),
        additionalDynamicTags
    );
    verifySnapshots(mockBackend.waitForLogs(2), 2);
  }

  private void givenWrapperPropertiesFile(String mavenVersion) throws IOException {
    String distributionUrl = "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/"
        + mavenVersion
        + "/apache-maven-"
        + mavenVersion
        + "-bin.zip";

    Properties properties = new Properties();
    properties.setProperty("distributionUrl", distributionUrl);

    Path propertiesFile = projectHome.resolve("maven/wrapper/maven-wrapper.properties");
    Files.createDirectories(propertiesFile.getParent());
    try (FileOutputStream fos = new FileOutputStream(propertiesFile.toFile())) {
      properties.store(fos, "");
    }
  }

  private void givenMavenProjectFiles(String projectFilesSources) throws Exception {
    Path projectResourcesPath =
        Paths.get(this.getClass().getClassLoader().getResource(projectFilesSources).toURI());
    copyFolder(projectResourcesPath, projectHome);

    Path sharedSettingsPath =
        Paths.get(this.getClass().getClassLoader().getResource("settings.mirror.xml").toURI());
    Files.copy(sharedSettingsPath, projectHome.resolve("settings.mirror.xml"));
  }

  private void copyFolder(Path src, Path dest) throws IOException {
    Files.walkFileTree(src, new SimpleFileVisitor<Path>() {
      @Override
      public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
          throws IOException {
        Files.createDirectories(dest.resolve(src.relativize(dir)));
        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
        Files.copy(file, dest.resolve(src.relativize(file)));
        return FileVisitResult.CONTINUE;
      }
    });
    // creating empty .git directory so that the tracer could detect projectFolder as repo root
    Files.createDirectory(projectHome.resolve(".git"));
  }

  /**
   * Installs the Maven wrapper distribution once per version under a per-version lock. {@code
   * org.apache.maven.wrapper.Installer} unzips without cross-process locking, so concurrent tests
   * sharing {@code ~/.m2/wrapper/dists} must serialize the initial installation per version.
   */
  private void ensureMavenWrapperInstalled(String mavenVersion) throws Exception {
    if (INSTALLED_WRAPPERS.contains(mavenVersion)) {
      return;
    }
    Path mavenUserHome = mavenUserHome();
    Files.createDirectories(mavenUserHome.resolve("wrapper").resolve("dists"));
    Object lock = WRAPPER_INSTALL_LOCKS.computeIfAbsent(mavenVersion, k -> new Object());
    synchronized (lock) {
      if (INSTALLED_WRAPPERS.contains(mavenVersion)) {
        return;
      }
      WrapperConfiguration configuration =
          WrapperExecutor.forProjectDirectory(projectHome).getConfiguration();
      Installer installer = new Installer(
          new TimedDownloader(
              WRAPPER_CONNECT_TIMEOUT_MILLIS,
              WRAPPER_READ_TIMEOUT_MILLIS,
              WRAPPER_DOWNLOAD_TIMEOUT_SECS
          ),
          new HashAlgorithmVerifier(),
          new PathAssembler(mavenUserHome)
      );
      Exception lastError = null;
      for (int attempt = 1; attempt <= DEPENDENCIES_DOWNLOAD_RETRIES; attempt++) {
        try {
          if (attempt > 1) {
            configuration.setAlwaysDownload(true);
          }
          installer.createDist(configuration);
          INSTALLED_WRAPPERS.add(mavenVersion);
          return;
        } catch (Exception e) {
          if (e instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            throw e;
          }
          lastError = e;
          LOGGER.warn(
              "Failed to install Maven wrapper {} (attempt {}/{})",
              mavenVersion,
              attempt,
              DEPENDENCIES_DOWNLOAD_RETRIES,
              e
          );
          if (attempt < DEPENDENCIES_DOWNLOAD_RETRIES) {
            Thread.sleep(RETRY_BACKOFF_MILLIS * attempt);
          }
        }
      }
      throw new AssertionError(
          "Failed to install Maven wrapper "
          + mavenVersion
          + " after "
          + DEPENDENCIES_DOWNLOAD_RETRIES
          + " attempts",
          lastError
      );
    }
  }

  private static final class TimedDownloader implements Downloader {
    private static final int BUFFER_SIZE = 8192;
    private final int connectTimeoutMillis;
    private final int readTimeoutMillis;
    private final int downloadTimeoutSecs;

    TimedDownloader(int connectTimeoutMillis, int readTimeoutMillis, int downloadTimeoutSecs) {
      this.connectTimeoutMillis = connectTimeoutMillis;
      this.readTimeoutMillis = readTimeoutMillis;
      this.downloadTimeoutSecs = downloadTimeoutSecs;
    }

    @Override
    public void download(URI address, Path destination) throws Exception {
      if (Files.exists(destination)) {
        return;
      }
      Files.createDirectories(destination.getParent());
      URLConnection connection = address.toURL().openConnection();
      connection.setConnectTimeout(connectTimeoutMillis);
      connection.setReadTimeout(readTimeoutMillis);
      connection.setRequestProperty("User-Agent", "mvnw/3.2.0");
      String userInfo = calculateUserInfo(address);
      if (userInfo != null) {
        String encoded =
            Base64.getEncoder().encodeToString(userInfo.getBytes(StandardCharsets.UTF_8));
        connection.setRequestProperty("Authorization", "Basic " + encoded);
      }
      long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(downloadTimeoutSecs);
      try (InputStream in = connection.getInputStream();
          OutputStream out = Files.newOutputStream(destination)
      ) {
        checkDownloadDeadline(address, deadlineNanos);
        byte[] buffer = new byte[BUFFER_SIZE];
        int bytesRead;
        while ((bytesRead = in.read(buffer)) != -1) {
          out.write(buffer, 0, bytesRead);
          checkDownloadDeadline(address, deadlineNanos);
        }
      } catch (IOException e) {
        Files.deleteIfExists(destination);
        throw e;
      } finally {
        if (connection instanceof HttpURLConnection) {
          ((HttpURLConnection) connection).disconnect();
        }
      }
    }

    private void checkDownloadDeadline(URI address, long deadlineNanos)
        throws SocketTimeoutException {
      if (System.nanoTime() - deadlineNanos > 0L) {
        throw new SocketTimeoutException(
            "Timed out downloading " + address + " after " + downloadTimeoutSecs + " seconds"
        );
      }
    }

    private static String calculateUserInfo(URI uri) {
      String username = System.getenv("MVNW_USERNAME");
      String password = System.getenv("MVNW_PASSWORD");
      if (username != null && password != null) {
        return username + ":" + password;
      }
      return uri.getUserInfo();
    }
  }

  private static Path mavenUserHome() {
    String mavenUserHome = System.getProperty("maven.user.home");
    if (mavenUserHome == null) {
      mavenUserHome = System.getenv("MAVEN_USER_HOME");
    }
    return mavenUserHome == null
        ? Paths.get(System.getProperty("user.home")).resolve(".m2")
        : Paths.get(mavenUserHome);
  }

  private static boolean supportsFileLock(String mavenVersion) {
    return new ComparableVersion(mavenVersion).compareTo(MAVEN_3_9_0) >= 0;
  }

  private int whenRunningMavenBuild(
      String mavenVersion,
      Map<String, String> additionalAgentArgs,
      List<String> additionalCommandLineParams,
      Map<String, String> additionalEnvVars,
      boolean setServiceName
  ) throws Exception {
    ensureMavenWrapperInstalled(mavenVersion);

    List<String> mvnCommand = new ArrayList<>();
    mvnCommand.add("-B");
    mvnCommand.add("test");
    mvnCommand.addAll(additionalCommandLineParams);

    boolean useFileLock = supportsFileLock(mavenVersion);
    ProcessBuilder processBuilder = createProcessBuilder(
        mvnCommand,
        true,
        setServiceName,
        useFileLock,
        additionalAgentArgs,
        additionalEnvVars
    );

    processBuilder.environment().put("DD_API_KEY", "01234567890abcdef123456789ABCDEF");

    boolean fixedDebugPort = System.getProperty("datadog.civisibility.smoketest.debug.parent") != null
        || System.getProperty("datadog.civisibility.smoketest.debug.child") != null;
    Lock repoLock =
        useFileLock && !fixedDebugPort ? MAVEN_REPO_LOCK.readLock() : MAVEN_REPO_LOCK.writeLock();
    for (int attempt = 1; attempt <= DEPENDENCIES_DOWNLOAD_RETRIES; attempt++) {
      ProcessResult result = null;
      TimeoutException timeoutException = null;
      repoLock.lock();
      try {
        result = runProcess(processBuilder.start(), PROCESS_TIMEOUT_SECS);
      } catch (TimeoutException e) {
        timeoutException = e;
      } finally {
        repoLock.unlock();
      }

      if (timeoutException == null && (result.exitCode == 0 || !result.transientDownloadError)) {
        return result.exitCode;
      }

      if (attempt == DEPENDENCIES_DOWNLOAD_RETRIES) {
        if (timeoutException != null) {
          throw timeoutException;
        }
        return result.exitCode;
      }

      LOGGER.warn(
          "Maven build ({}) attempt {}/{} failed due to transient error ({}); retrying",
          mavenVersion,
          attempt,
          DEPENDENCIES_DOWNLOAD_RETRIES,
          timeoutException != null ? timeoutException.getMessage() : "dependency resolution error"
      );
      mockBackend.clearReceived();
      cleanBuildTargets(projectHome);
      Thread.sleep(RETRY_BACKOFF_MILLIS * attempt);
    }

    throw new IllegalStateException("Unreachable retry loop termination");
  }

  private static void cleanBuildTargets(Path root) throws IOException {
    List<Path> targetDirs = new ArrayList<>();
    Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
      @Override
      public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
        Path fileName = dir.getFileName();
        if (fileName != null && "target".equals(fileName.toString())) {
          targetDirs.add(dir);
          return FileVisitResult.SKIP_SUBTREE;
        }
        return FileVisitResult.CONTINUE;
      }
    });
    for (Path targetDir : targetDirs) {
      Files.walkFileTree(targetDir, new SimpleFileVisitor<Path>() {
        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
          Files.deleteIfExists(file);
          return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
          if (exc != null) {
            throw exc;
          }
          Files.deleteIfExists(dir);
          return FileVisitResult.CONTINUE;
        }
      });
    }
  }

  private static ProcessResult runProcess(Process p, int timeoutSecs) throws Exception {
    AtomicBoolean transientDownloadError = new AtomicBoolean();
    StreamConsumer errorGobbler =
        new StreamConsumer(p.getErrorStream(), "ERROR", transientDownloadError);
    StreamConsumer outputGobbler =
        new StreamConsumer(p.getInputStream(), "OUTPUT", transientDownloadError);
    outputGobbler.start();
    errorGobbler.start();

    boolean exited;
    try {
      exited = p.waitFor(timeoutSecs, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      try {
        terminateProcessTree(p);
      } catch (InterruptedException ignored) {
        // preserving interrupt status below
      }
      Thread.currentThread().interrupt();
      throw e;
    }

    if (!exited) {
      boolean terminated = terminateProcessTree(p);
      outputGobbler.join(5_000);
      errorGobbler.join(5_000);
      if (!terminated) {
        throw new IllegalStateException(
            "Instrumented process or its descendant forks failed to terminate within "
            + PROCESS_TERMINATION_TIMEOUT_SECS
            + " seconds after timing out at "
            + timeoutSecs
            + " seconds"
        );
      }
      throw new TimeoutException(
          "Instrumented process failed to exit within " + timeoutSecs + " seconds"
      );
    }

    outputGobbler.join(5_000);
    errorGobbler.join(5_000);
    return new ProcessResult(p.exitValue(), transientDownloadError.get());
  }

  /**
   * Forcibly stops {@code p} and any descendant processes (such as Surefire forks) and waits for
   * all of them to exit before returning, so a retry cannot race with a surviving fork on {@code
   * mockBackend} or {@code projectHome/target}.
   */
  private static boolean terminateProcessTree(Process p) throws InterruptedException {
    try {
      Method toHandleMethod = Process.class.getMethod("toHandle");
      return terminateProcessTreeJava9(p, toHandleMethod);
    } catch (NoSuchMethodException e) {
      return terminateProcessTreeJava8(p);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw e;
    } catch (Exception e) {
      LOGGER.warn("Failed to terminate process tree via ProcessHandle; falling back", e);
      return terminateProcessTreeJava8(p);
    }
  }

  private static boolean terminateProcessTreeJava9(Process p, Method toHandleMethod)
      throws Exception {
    Object rootHandle = toHandleMethod.invoke(p);
    Class<?> processHandleClass = Class.forName("java.lang.ProcessHandle");
    Method descendantsMethod = processHandleClass.getMethod("descendants");
    Method destroyForciblyMethod = processHandleClass.getMethod("destroyForcibly");
    Method onExitMethod = processHandleClass.getMethod("onExit");
    Method isAliveMethod = processHandleClass.getMethod("isAlive");

    Set<Object> descendants = new LinkedHashSet<>();
    collectProcessHandleDescendants(rootHandle, descendantsMethod, descendants);

    p.destroyForcibly();

    collectProcessHandleDescendants(rootHandle, descendantsMethod, descendants);
    for (Object handle : new ArrayList<>(descendants)) {
      collectProcessHandleDescendants(handle, descendantsMethod, descendants);
    }
    for (Object handle : descendants) {
      destroyForciblyMethod.invoke(handle);
    }

    long deadlineNanos =
        System.nanoTime() + TimeUnit.SECONDS.toNanos(PROCESS_TERMINATION_TIMEOUT_SECS);
    boolean allExited = p.waitFor(PROCESS_TERMINATION_TIMEOUT_SECS, TimeUnit.SECONDS);
    for (Object handle : descendants) {
      if (Boolean.TRUE.equals(isAliveMethod.invoke(handle))) {
        long remainingMillis =
            Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
        CompletableFuture<?> onExit = (CompletableFuture<?>) onExitMethod.invoke(handle);
        try {
          onExit.get(remainingMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
          allExited = false;
        } catch (ExecutionException e) {
          LOGGER.warn("Error awaiting descendant process exit", e);
        }
      }
      if (Boolean.TRUE.equals(isAliveMethod.invoke(handle))) {
        allExited = false;
      }
    }
    return allExited && !p.isAlive();
  }

  private static void collectProcessHandleDescendants(
      Object handle,
      Method descendantsMethod,
      Set<Object> sink
  ) throws Exception {
    try (Stream<?> stream = (Stream<?>) descendantsMethod.invoke(handle)) {
      stream.forEach(sink::add);
    }
  }

  private static boolean terminateProcessTreeJava8(Process p) throws InterruptedException {
    String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    long pid = tryExtractPosixPid(p);
    if (pid <= 0L || osName.contains("win")) {
      p.destroyForcibly();
      p.waitFor(PROCESS_TERMINATION_TIMEOUT_SECS, TimeUnit.SECONDS);
      return false;
    }

    Set<Long> descendantPids = new LinkedHashSet<>();
    boolean enumerated = collectDescendantPidsPosix(singleton(pid), descendantPids);

    p.destroyForcibly();

    List<Long> rootsAfterKill = new ArrayList<>(descendantPids.size() + 1);
    rootsAfterKill.add(pid);
    rootsAfterKill.addAll(descendantPids);
    enumerated &= collectDescendantPidsPosix(rootsAfterKill, descendantPids);

    if (!descendantPids.isEmpty()) {
      killPidsPosix(descendantPids);
    }

    long deadlineNanos =
        System.nanoTime() + TimeUnit.SECONDS.toNanos(PROCESS_TERMINATION_TIMEOUT_SECS);
    boolean rootExited = p.waitFor(PROCESS_TERMINATION_TIMEOUT_SECS, TimeUnit.SECONDS);
    List<Long> remaining = new ArrayList<>(descendantPids);
    while (!remaining.isEmpty()) {
      List<Long> stillAlive = new ArrayList<>();
      for (Long descPid : remaining) {
        if (isPidAlivePosix(descPid)) {
          stillAlive.add(descPid);
        }
      }
      remaining = stillAlive;
      if (remaining.isEmpty() || System.nanoTime() - deadlineNanos >= 0L) {
        break;
      }
      Thread.sleep(50L);
    }
    return enumerated && rootExited && !p.isAlive() && remaining.isEmpty();
  }

  private static long tryExtractPosixPid(Process p) {
    Class<?> clazz = p.getClass();
    while (clazz != null) {
      try {
        Field pidField = clazz.getDeclaredField("pid");
        pidField.setAccessible(true);
        return ((Number) pidField.get(p)).longValue();
      } catch (NoSuchFieldException e) {
        clazz = clazz.getSuperclass();
      } catch (Exception e) {
        return -1L;
      }
    }
    return -1L;
  }

  private static boolean collectDescendantPidsPosix(Collection<Long> rootPids, Set<Long> sink)
      throws InterruptedException {
    Map<Long, List<Long>> childrenByParent = new HashMap<>();
    Process ps = null;
    try {
      ps = new ProcessBuilder("ps", "-eo", "pid=,ppid=").start();
      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(ps.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = reader.readLine()) != null) {
          String trimmed = line.trim();
          if (trimmed.isEmpty()) {
            continue;
          }
          String[] parts = trimmed.split("\\s+");
          if (parts.length == 2) {
            long childPid = Long.parseLong(parts[0]);
            long parentPid = Long.parseLong(parts[1]);
            childrenByParent
              .computeIfAbsent(parentPid, k -> new ArrayList<>())
              .add(childPid);
          }
        }
      }
      if (!ps.waitFor(5, TimeUnit.SECONDS) || ps.exitValue() != 0) {
        ps.destroyForcibly();
        return false;
      }
    } catch (InterruptedException e) {
      if (ps != null) {
        ps.destroyForcibly();
      }
      Thread.currentThread().interrupt();
      throw e;
    } catch (Exception e) {
      if (ps != null) {
        ps.destroyForcibly();
      }
      LOGGER.warn("Failed to enumerate descendant processes for PIDs {}", rootPids, e);
      return false;
    }

    Deque<Long> queue = new ArrayDeque<>(rootPids);
    while (!queue.isEmpty()) {
      long current = queue.removeFirst();
      List<Long> children = childrenByParent.get(current);
      if (children != null) {
        for (Long child : children) {
          if (sink.add(child)) {
            queue.addLast(child);
          }
        }
      }
    }
    return true;
  }

  private static void killPidsPosix(Set<Long> pids) throws InterruptedException {
    List<String> command = new ArrayList<>(pids.size() + 2);
    command.add("kill");
    command.add("-9");
    for (Long pid : pids) {
      command.add(Long.toString(pid));
    }
    Process kill = null;
    try {
      kill = new ProcessBuilder(command).start();
      if (!kill.waitFor(5, TimeUnit.SECONDS)) {
        kill.destroyForcibly();
      }
    } catch (InterruptedException e) {
      if (kill != null) {
        kill.destroyForcibly();
      }
      Thread.currentThread().interrupt();
      throw e;
    } catch (Exception e) {
      if (kill != null) {
        kill.destroyForcibly();
      }
      LOGGER.warn("Failed to forcibly kill descendant PIDs {}", pids, e);
    }
  }

  private static boolean isPidAlivePosix(long pid) throws InterruptedException {
    Process check = null;
    try {
      check = new ProcessBuilder("ps", "-o", "stat=", "-p", Long.toString(pid)).start();
      String stat = null;
      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(check.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = reader.readLine()) != null) {
          String trimmed = line.trim();
          if (!trimmed.isEmpty()) {
            stat = trimmed;
          }
        }
      }
      if (!check.waitFor(2, TimeUnit.SECONDS)) {
        check.destroyForcibly();
        return true;
      }
      if (check.exitValue() != 0 || stat == null || stat.isEmpty()) {
        return false;
      }
      // A zombie ('Z') process has already exited and cannot hold files or send events.
      return !stat.startsWith("Z");
    } catch (InterruptedException e) {
      if (check != null) {
        check.destroyForcibly();
      }
      Thread.currentThread().interrupt();
      throw e;
    } catch (Exception e) {
      if (check != null) {
        check.destroyForcibly();
      }
      return true;
    }
  }

  private static final class ProcessResult {
    final int exitCode;
    final boolean transientDownloadError;

    ProcessResult(int exitCode, boolean transientDownloadError) {
      this.exitCode = exitCode;
      this.transientDownloadError = transientDownloadError;
    }
  }

  private static boolean isTransientDownloadErrorLine(String line) {
    return line.contains("Could not transfer artifact")
        || line.contains("Could not transfer metadata")
        || line.contains("PluginResolutionException")
        || line.contains("DependencyResolutionException")
        || line.contains("UnresolvableModelException")
        || line.contains("Failed to retrieve plugin descriptor")
        || line.contains("Could not resolve dependencies for project")
        || line.contains("Could not acquire read lock")
        || line.contains("Could not acquire write lock")
        || line.contains("Connection reset")
        || line.contains("Connect timed out")
        || line.contains("Read timed out")
        || line.contains("SocketTimeoutException")
        || line.contains("Premature end of Content-Length");
  }

  ProcessBuilder createProcessBuilder(
      List<String> mvnCommand,
      boolean runWithAgent,
      boolean setServiceName,
      boolean useFileLock,
      Map<String, String> additionalAgentArgs,
      Map<String, String> additionalEnvVars
  ) {
    String mavenRunnerShadowJar = System.getProperty("datadog.smoketest.maven.jar.path");
    assertTrue(new File(mavenRunnerShadowJar).isFile());

    List<String> command = new ArrayList<>();
    command.add(javaPath());
    command.addAll(jvmArguments(runWithAgent, setServiceName, useFileLock, additionalAgentArgs));
    command.addAll(asList("-jar", mavenRunnerShadowJar));
    command.addAll(programArguments());

    if (System.getenv().get("MAVEN_REPOSITORY_PROXY") != null) {
      command.addAll(asList("-s", projectHome.toAbsolutePath() + "/settings.mirror.xml"));
    }
    command.addAll(mvnCommand);

    ProcessBuilder processBuilder = new ProcessBuilder(command);
    processBuilder.directory(projectHome.toFile());

    processBuilder.environment().put("JAVA_HOME", System.getProperty("java.home"));
    for (Map.Entry<String, String> envVar : additionalEnvVars.entrySet()) {
      processBuilder.environment().put(envVar.getKey(), envVar.getValue());
    }

    String mavenRepositoryProxy = System.getenv("MAVEN_REPOSITORY_PROXY");
    if (mavenRepositoryProxy != null) {
      processBuilder.environment().put("MAVEN_REPOSITORY_PROXY", mavenRepositoryProxy);
    }
    disableCdsOnLinuxArm64(processBuilder.environment());

    return processBuilder;
  }

  List<String> jvmArguments(
      boolean runWithAgent,
      boolean setServiceName,
      boolean useFileLock,
      Map<String, String> additionalAgentArgs
  ) {
    List<String> arguments = new ArrayList<>();
    arguments.add("-D" + MavenWrapperMain.MVNW_VERBOSE + "=true");
    arguments.add("-Duser.dir=" + projectHome.toAbsolutePath());
    arguments.add("-Dmaven.mainClass=org.apache.maven.cli.MavenCli");
    arguments.add("-Dmaven.multiModuleProjectDirectory=" + projectHome.toAbsolutePath());
    arguments.add("-Dmaven.artifact.threads=10");
    if (useFileLock) {
      arguments.add("-Daether.syncContext.named.factory=file-lock");
      arguments.add("-Daether.syncContext.named.nameMapper=file-gav");
      arguments.add("-Daether.syncContext.named.time=" + PROCESS_TIMEOUT_SECS);
    }
    if (runWithAgent) {
      arguments.addAll(
          buildJvmArguments(
              mockBackend.getIntakeUrl(),
              setServiceName ? TEST_SERVICE_NAME : null,
              additionalAgentArgs
          )
      );
    }
    return arguments;
  }

  List<String> programArguments() {
    return singletonList(projectHome.toAbsolutePath().toString());
  }

  private static class StreamConsumer extends Thread {
    final InputStream is;
    final String messagePrefix;
    final AtomicBoolean transientDownloadError;

    StreamConsumer(InputStream is, String messagePrefix, AtomicBoolean transientDownloadError) {
      this.is = is;
      this.messagePrefix = messagePrefix;
      this.transientDownloadError = transientDownloadError;
    }

    @Override
    public void run() {
      try {
        BufferedReader br = new BufferedReader(new InputStreamReader(is));
        String line;
        while ((line = br.readLine()) != null) {
          if (isTransientDownloadErrorLine(line)) {
            transientDownloadError.set(true);
          }
          // DEBUG: logback.xml keeps this logger at INFO, so subprocess output — which may contain
          // secrets (env vars, agent args) — never reaches JUnit XML reports.
          LOGGER.debug("{}: {}", messagePrefix, line);
        }
      } catch (IOException e) {
        LOGGER.warn("Error reading process stream", e);
      }
    }
  }

  private static Properties loadLatestToolVersions() {
    Properties properties = new Properties();
    try (InputStream stream =
        MavenSmokeTest.class
      .getClassLoader()
      .getResourceAsStream("latest-tool-versions.properties")) {
      if (stream == null) {
        throw new IllegalStateException(
            "Could not find latest-tool-versions.properties on classpath"
        );
      }
      properties.load(stream);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
    return properties;
  }

  private static String getLatestMavenVersion() {
    String version = LATEST_TOOL_VERSIONS.getProperty("maven.latest");
    LOGGER.info("Will run the 'latest' tests with Maven version {}", version);
    return version;
  }

  private static String getLatestMavenSurefireVersion() {
    String version = LATEST_TOOL_VERSIONS.getProperty("maven-surefire.latest");
    LOGGER.info("Will run the 'latest' tests with Maven Surefire version {}", version);
    return version;
  }

  private static BitSet bits(int... indices) {
    BitSet bitSet = new BitSet();
    for (int i : indices) {
      bitSet.set(i);
    }
    return bitSet;
  }

  private static String resolveLatestMaven(String mavenVersion) {
    return "latest".equals(mavenVersion) ? LATEST_MAVEN_VERSION : mavenVersion;
  }
}
