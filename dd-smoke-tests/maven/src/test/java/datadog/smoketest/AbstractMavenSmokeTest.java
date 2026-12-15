package datadog.smoketest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import datadog.environment.JavaVirtualMachine;
import datadog.trace.api.config.CiVisibilityConfig;
import datadog.trace.civisibility.CiVisibilitySmokeTest;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.maven.wrapper.MavenWrapperMain;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class AbstractMavenSmokeTest extends CiVisibilitySmokeTest {

  protected static final String MAVEN_RUN_COLUMNS =
      "scenario                   | projectName                                       | mavenVersion                 | expectedEvents | expectedCoverages | expectSuccess | testsSkipping | flakyRetries | jacocoCoverage | commandLineParams                                                | minSupportedJavaVersion";

  private static final Logger LOGGER = LoggerFactory.getLogger(AbstractMavenSmokeTest.class);

  private static final String LATEST_MAVEN_VERSION = getLatestMavenVersion();

  private static final String TEST_SERVICE_NAME = "test-maven-service";

  private static final int DEPENDENCIES_DOWNLOAD_TIMEOUT_SECS = 120;
  private static final int PROCESS_TIMEOUT_SECS = 60;
  private static final int DEPENDENCIES_DOWNLOAD_RETRIES = 5;

  @TempDir protected Path projectHome;

  protected final MockBackend mockBackend = new MockBackend();

  // Each Gradle worker needs its own wrapper and artifact caches, including on older Maven
  // versions.
  private final Path mavenHome =
      Paths.get(
              System.getProperty("datadog.smoketest.builddir", "build"),
              "maven-smoke",
              getClass().getSimpleName())
          .toAbsolutePath();
  private final Set<String> loadedDependencies = new HashSet<>();

  @BeforeEach
  void resetMockBackend() {
    assumeFalse(JavaVirtualMachine.isJavaVersion(27), "JDK 27 TODO: address failing test");
    assumeFalse(JavaVirtualMachine.isJavaVersion(28), "TODO(JDK-28-EA): address failing test");
    mockBackend.reset();
  }

  @AfterEach
  void reportForkedJvmCrashes() {
    reportJvmCrashLogs(projectHome);
  }

  @AfterAll
  void closeMockBackend() throws Exception {
    mockBackend.close();
  }

  protected void verifyMavenRun(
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
    mavenVersion = resolveLatestMaven(mavenVersion);
    System.out.println("Starting: " + projectName + " " + mavenVersion);
    assumeTrue(
        JavaVirtualMachine.isJavaVersionAtLeast(minSupportedJavaVersion),
        "Current JVM is not compatible with minimum required version " + minSupportedJavaVersion);

    givenWrapperPropertiesFile(mavenVersion);
    givenMavenProjectFiles(projectName);
    givenMavenDependenciesAreLoaded(projectName, mavenVersion);

    mockBackend.givenFlakyRetries(flakyRetries);
    mockBackend.givenFlakyTest(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "datadog.smoke.TestFailed",
        "test_failed");
    mockBackend.givenFlakyTest(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "classpath:datadog/smoke/basic_arithmetic.feature:Basic Arithmetic",
        "Basic Arithmetic - Addition"); // cucumber.junit-platform.naming-strategy=long

    mockBackend.givenTestsSkipping(testsSkipping);
    mockBackend.givenSkippableTest(
        "Maven Smoke Tests Project maven-surefire-plugin default-test",
        "datadog.smoke.TestSucceed",
        "test_to_skip_with_itr",
        Collections.singletonMap("src/main/java/datadog/smoke/Calculator.java", bits(9)));

    mockBackend.givenImpactedTestsDetection(true);

    boolean coverageReportExpected =
        jacocoCoverage
            && CiVisibilitySmokeTest.class
                    .getClassLoader()
                    .getResource(projectName + "/coverage_report_event.ftl")
                != null;
    if (coverageReportExpected) {
      mockBackend.givenCodeCoverageReportUpload(true);
    }

    Map<String, String> agentArgs =
        jacocoCoverage
            ? Collections.singletonMap(
                CiVisibilityConfig.CIVISIBILITY_JACOCO_PLUGIN_VERSION, JACOCO_PLUGIN_VERSION)
            : Collections.emptyMap();
    int exitCode =
        whenRunningMavenBuild(agentArgs, commandLineParams, Collections.emptyMap(), true);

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
        mockBackend.waitForCoverages(expectedCoverages));
    verifyTelemetryMetrics(
        mockBackend.getAllReceivedTelemetryMetrics(),
        mockBackend.getAllReceivedTelemetryDistributions(),
        expectedEvents);

    if (coverageReportExpected) {
      List<datadog.trace.civisibility.CiVisibilityTestUtils.CoverageReport> reports =
          mockBackend.waitForCoverageReports(1);
      String realProjectHome = projectHome.toRealPath().toString();
      verifyCoverageReports(
          projectName, reports, Collections.singletonMap("ci_workspace_path", realProjectHome));
    }
  }

  protected void givenWrapperPropertiesFile(String mavenVersion) throws IOException {
    String distributionUrl =
        "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/"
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

  protected void givenMavenProjectFiles(String projectFilesSources) throws Exception {
    Path projectResourcesPath =
        Paths.get(this.getClass().getClassLoader().getResource(projectFilesSources).toURI());
    copyFolder(projectResourcesPath, projectHome);

    Path sharedSettingsPath =
        Paths.get(this.getClass().getClassLoader().getResource("settings.mirror.xml").toURI());
    Files.copy(sharedSettingsPath, projectHome.resolve("settings.mirror.xml"));
  }

  private void copyFolder(Path src, Path dest) throws IOException {
    Files.walkFileTree(
        src,
        new SimpleFileVisitor<Path>() {
          @Override
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
              throws IOException {
            Files.createDirectories(dest.resolve(src.relativize(dir)));
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
              throws IOException {
            Files.copy(file, dest.resolve(src.relativize(file)));
            return FileVisitResult.CONTINUE;
          }
        });

    // creating empty .git directory so that the tracer could detect projectFolder as repo root
    Files.createDirectory(projectHome.resolve(".git"));
  }

  /**
   * Sometimes Maven has problems downloading project dependencies because of intermittent network
   * issues. Here, in order to reduce flakiness, we ensure that all of the dependencies are loaded
   * (retrying if necessary), before proceeding with running the build.
   */
  protected void givenMavenDependenciesAreLoaded(String projectName, String mavenVersion)
      throws Exception {
    givenMavenDependenciesAreLoaded(projectName, mavenVersion, Collections.emptyMap());
  }

  protected void givenMavenDependenciesAreLoaded(
      String projectName, String mavenVersion, Map<String, String> additionalEnvVars)
      throws Exception {
    loadDependenciesOnce(
        projectName + ":" + mavenVersion,
        Collections.singletonList(
            "org.apache.maven.plugins:maven-dependency-plugin:3.6.1:go-offline"),
        additionalEnvVars);
    // Dependencies below are downloaded separately because they are not declared in the project,
    // but are added at runtime by the tracer.
    loadToolOnce("com.datadoghq:dd-javac-plugin:" + JAVAC_PLUGIN_VERSION, additionalEnvVars);
    loadToolOnce("org.jacoco:jacoco-maven-plugin:" + JACOCO_PLUGIN_VERSION, additionalEnvVars);
  }

  private void loadToolOnce(String artifact, Map<String, String> additionalEnvVars)
      throws Exception {
    loadDependenciesOnce(
        artifact,
        Arrays.asList(
            "org.apache.maven.plugins:maven-dependency-plugin:3.6.1:get", "-Dartifact=" + artifact),
        additionalEnvVars);
  }

  private void loadDependenciesOnce(
      String key, List<String> mvnCommand, Map<String, String> additionalEnvVars) throws Exception {
    if (!loadedDependencies.contains(key)) {
      retryUntilSuccessfulOrNoAttemptsLeft(mvnCommand, additionalEnvVars);
      loadedDependencies.add(key);
    }
  }

  private void retryUntilSuccessfulOrNoAttemptsLeft(
      List<String> mvnCommand, Map<String, String> additionalEnvVars) throws Exception {
    ProcessBuilder processBuilder =
        createProcessBuilder(mvnCommand, false, false, Collections.emptyMap(), additionalEnvVars);
    for (int attempt = 0; attempt < DEPENDENCIES_DOWNLOAD_RETRIES; attempt++) {
      try {
        int exitCode = runProcess(processBuilder.start(), DEPENDENCIES_DOWNLOAD_TIMEOUT_SECS);
        if (exitCode == 0) {
          return;
        }
      } catch (TimeoutException e) {
        LOGGER.warn("Failed dependency resolution with exception: ", e);
      }
    }
    throw new AssertionError(
        "Tried "
            + DEPENDENCIES_DOWNLOAD_RETRIES
            + " times to execute "
            + mvnCommand
            + " and failed");
  }

  protected int whenRunningMavenBuild(
      Map<String, String> additionalAgentArgs,
      List<String> additionalCommandLineParams,
      Map<String, String> additionalEnvVars,
      boolean setServiceName)
      throws Exception {
    List<String> mvnCommand = new ArrayList<>();
    mvnCommand.add("-B");
    mvnCommand.add("test");
    mvnCommand.addAll(additionalCommandLineParams);

    ProcessBuilder processBuilder =
        createProcessBuilder(
            mvnCommand, true, setServiceName, additionalAgentArgs, additionalEnvVars);

    processBuilder.environment().put("DD_API_KEY", "01234567890abcdef123456789ABCDEF");

    return runProcess(processBuilder.start(), PROCESS_TIMEOUT_SECS);
  }

  private static int runProcess(Process p, int timeoutSecs) throws Exception {
    StreamConsumer errorGobbler = new StreamConsumer(p.getErrorStream(), "ERROR");
    StreamConsumer outputGobbler = new StreamConsumer(p.getInputStream(), "OUTPUT");
    outputGobbler.start();
    errorGobbler.start();

    if (!p.waitFor(timeoutSecs, TimeUnit.SECONDS)) {
      p.destroyForcibly();
      throw new TimeoutException(
          "Instrumented process failed to exit within " + timeoutSecs + " seconds");
    }

    return p.exitValue();
  }

  ProcessBuilder createProcessBuilder(
      List<String> mvnCommand,
      boolean runWithAgent,
      boolean setServiceName,
      Map<String, String> additionalAgentArgs,
      Map<String, String> additionalEnvVars) {
    String mavenRunnerShadowJar = System.getProperty("datadog.smoketest.maven.jar.path");
    assertTrue(new File(mavenRunnerShadowJar).isFile());

    List<String> command = new ArrayList<>();
    command.add(javaPath());
    command.addAll(jvmArguments(runWithAgent, setServiceName, additionalAgentArgs));
    command.addAll(Arrays.asList("-jar", mavenRunnerShadowJar));
    command.addAll(programArguments());

    if (System.getenv().get("MAVEN_REPOSITORY_PROXY") != null) {
      command.addAll(Arrays.asList("-s", projectHome.toAbsolutePath() + "/settings.mirror.xml"));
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
      boolean runWithAgent, boolean setServiceName, Map<String, String> additionalAgentArgs) {
    List<String> arguments = new ArrayList<>();
    arguments.add("-D" + MavenWrapperMain.MVNW_VERBOSE + "=true");
    arguments.add("-Duser.dir=" + projectHome.toAbsolutePath());
    arguments.add("-Dmaven.user.home=" + mavenHome);
    arguments.add("-Dmaven.repo.local=" + mavenHome.resolve("repository"));
    arguments.add("-Dmaven.mainClass=org.apache.maven.cli.MavenCli");
    arguments.add("-Dmaven.multiModuleProjectDirectory=" + projectHome.toAbsolutePath());
    arguments.add("-Dmaven.artifact.threads=10");
    if (runWithAgent) {
      arguments.addAll(
          buildJvmArguments(
              mockBackend.getIntakeUrl(),
              setServiceName ? TEST_SERVICE_NAME : null,
              additionalAgentArgs));
    }
    return arguments;
  }

  List<String> programArguments() {
    return Collections.singletonList(projectHome.toAbsolutePath().toString());
  }

  private static class StreamConsumer extends Thread {
    final InputStream is;
    final String messagePrefix;

    StreamConsumer(InputStream is, String messagePrefix) {
      this.is = is;
      this.messagePrefix = messagePrefix;
    }

    @Override
    public void run() {
      try {
        BufferedReader br = new BufferedReader(new InputStreamReader(is));
        String line;
        while ((line = br.readLine()) != null) {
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
            "Could not find latest-tool-versions.properties on classpath");
      }
      properties.load(stream);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
    return properties;
  }

  private static String getLatestMavenVersion() {
    String version = loadLatestToolVersions().getProperty("maven.latest");
    LOGGER.info("Will run the 'latest' tests with Maven version {}", version);
    return version;
  }

  protected static String getLatestMavenSurefireVersion() {
    String version = loadLatestToolVersions().getProperty("maven-surefire.latest");
    LOGGER.info("Will run the 'latest' tests with Maven Surefire version {}", version);
    return version;
  }

  protected static BitSet bits(int... indices) {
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
