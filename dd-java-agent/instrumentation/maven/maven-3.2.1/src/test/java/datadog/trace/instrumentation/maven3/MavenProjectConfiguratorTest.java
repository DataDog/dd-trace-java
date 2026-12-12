package datadog.trace.instrumentation.maven3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.api.Config;
import datadog.trace.api.civisibility.domain.BuildSessionSettings;
import datadog.trace.api.civisibility.domain.JavaAgent;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MavenProjectConfiguratorTest extends AbstractMavenTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(MavenProjectConfiguratorTest.class);

  private static final String OLDEST_SUPPORTED_SUREFIRE_VERSION = "2.17";
  private static final ComparableVersion MAVEN_3_0_0 = new ComparableVersion("3.0.0");
  private static final ComparableVersion MAVEN_3_6_3 = new ComparableVersion("3.6.3");

  public static Stream<Arguments> surefireVersions() {
    return Stream.of(
        Arguments.of(
            "sampleProject/pom.xml", "test", new String[] {"-X", "-DargLine=-DmyArgLineProp=true"}),
        Arguments.of(
            "sampleProject/pom.xml",
            "surefire:test",
            new String[] {"-X", "-DargLine=-DmyArgLineProp=true"}),
        Arguments.of("sampleProjectArgLine/pom.xml", "test", new String[] {"-X"}),
        Arguments.of("sampleProjectArgLine/pom.xml", "surefire:test", new String[] {"-X"}),
        Arguments.of("sampleProjectSurefireArgLine/pom.xml", "test", new String[] {"-X"}),
        Arguments.of("sampleProjectSurefireArgLine/pom.xml", "surefire:test", new String[] {"-X"}),
        Arguments.of(
            "sampleProjectSurefireLateProcessingArgLine/pom.xml", "test", new String[] {"-X"}));
  }

  public static Stream<Arguments> oldestAndNewestSurefirePluginVersions() {
    return Stream.of(
        Arguments.of(OLDEST_SUPPORTED_SUREFIRE_VERSION, MAVEN_3_0_0),
        Arguments.of(getLatestMavenSurefireVersion(), MAVEN_3_6_3));
  }

  public static Stream<Arguments> argLineReferenceCases() {
    return Stream.of(
        Arguments.of(
            "@{argLine} -DexplicitProp=true", OLDEST_SUPPORTED_SUREFIRE_VERSION, MAVEN_3_0_0),
        Arguments.of(
            "${argLine} -DexplicitProp=true", OLDEST_SUPPORTED_SUREFIRE_VERSION, MAVEN_3_0_0),
        Arguments.of(
            "@{argLine} -DexplicitProp=true", getLatestMavenSurefireVersion(), MAVEN_3_6_3),
        Arguments.of(
            "${argLine} -DexplicitProp=true", getLatestMavenSurefireVersion(), MAVEN_3_6_3));
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testTracerInjection(String pomPath, String goal, String[] additionalCmdLineArgs)
      throws Exception {
    ByteArrayOutputStream stdOutBaos = new ByteArrayOutputStream();
    PrintStream buildOutput = new PrintStream(stdOutBaos);

    ByteArrayOutputStream stdErrBaos = new ByteArrayOutputStream();
    PrintStream buildError = new PrintStream(stdErrBaos);

    try {
      executeMaven(
          this::injectTracer, pomPath, goal, buildOutput, buildError, additionalCmdLineArgs);

      boolean javaAgentInjected = false;
      boolean argLinePreserved = false;

      byte[] buildOutputBytes = stdOutBaos.toByteArray();
      BufferedReader buildOutputReader =
          new BufferedReader(new InputStreamReader(new ByteArrayInputStream(buildOutputBytes)));
      String buildOutputLine;
      while ((buildOutputLine = buildOutputReader.readLine()) != null) {
        javaAgentInjected |= buildOutputLine.contains("TEST JAVA AGENT STARTED");
        argLinePreserved |=
            buildOutputLine.contains("surefire")
                && buildOutputLine.contains("Forking command line")
                && buildOutputLine.contains("-DmyArgLineProp=true");
      }

      assertTrue(javaAgentInjected, "Tracer wasn't injected");
      assertTrue(argLinePreserved, "Original argLine was not preserved");

    } catch (Exception | Error e) {
      LOGGER.info("Build output:\n\n{}", stdOutBaos);
      LOGGER.info("Build error:\n\n{}", stdErrBaos);
      throw e;
    }
  }

  private boolean injectTracer(ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }
    MavenSession session = executionEvent.getSession();
    MavenProject project = executionEvent.getProject();

    try {
      Config config = mock(Config.class);
      when(config.isCiVisibilityAutoConfigurationEnabled()).thenReturn(true);
      when(config.getCiVisibilityDebugPort()).thenReturn(null);
      when(config.getCiVisibilityAgentJarFile())
          .thenReturn(new File(MavenUtilsTest.class.getResource("simple-agent.jar").toURI()));
      MavenProjectConfigurator.INSTANCE.configureTracer(
          session, project, mojoExecution, Collections.emptyMap(), config);
      return true;

    } catch (URISyntaxException e) {
      throw new RuntimeException(e);
    }
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testTracerAddedJacocoInjectedIntoExplicitSurefireArgLineWithoutArgLineReference(
      String surefireVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    File pomFile =
        createTempProject(
            projectDir,
            "    <argLine>-DprojectArgLineProp=shouldNotBePulledIn</argLine>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + surefireVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>-DexplicitArgLineProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    AtomicReference<JavaAgent> detectedJacocoAgent = new AtomicReference<>();
    AtomicReference<String> dedicatedProperty = new AtomicReference<>();
    AtomicReference<String> projectArgLineProperty = new AtomicReference<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile, "test", true, detectedJacocoAgent, dedicatedProperty, projectArgLineProperty);

    assertNotNull(dedicatedProperty.get(), "Dedicated JaCoCo argLine property should be set");
    assertEquals(
        "-DprojectArgLineProp=shouldNotBePulledIn",
        projectArgLineProperty.get(),
        "Project argLine property should remain untouched by tracer-added JaCoCo");
    assertNotNull(detectedJacocoAgent.get(), "MavenUtils.getJacocoAgent should detect JaCoCo");
    assertTrue(
        detectedJacocoAgent.get().getPath().contains("org.jacoco.agent"),
        "Detected agent should be JaCoCo: " + detectedJacocoAgent.get().getPath());

    String forkingLine = findForkingCommandLine(buildOutput);
    assertTrue(buildOutput.contains("TEST JAVA AGENT STARTED"), "Tracer wasn't injected");
    assertTrue(
        forkingLine.contains("-DexplicitArgLineProp=true"),
        "Explicit Surefire argLine was not preserved: " + forkingLine);
    assertFalse(
        forkingLine.contains("-DprojectArgLineProp=shouldNotBePulledIn"),
        "Project's own argLine property must not be pulled in: " + forkingLine);
    assertEquals(
        2,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have exactly one JaCoCo agent and one tracer agent: " + forkingLine);
    assertEquals(
        1,
        countOccurrences(forkingLine, "-runtime.jar="),
        "JaCoCo agent should appear exactly once: " + forkingLine);
    assertTrue(
        forkingLine.indexOf("org.jacoco.agent") < forkingLine.indexOf("simple-agent.jar"),
        "JaCoCo agent must precede tracer agent: " + forkingLine);
    assertTrue(
        Files.exists(projectDir.resolve("target/jacoco.exec")),
        "jacoco.exec should be produced by forked test JVM");
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testTracerAddedJacocoInjectedIntoExplicitFailsafeArgLineWithoutArgLineReference(
      String failsafeVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    File pomFile =
        createTempProject(
            projectDir,
            "    <argLine>-DprojectArgLineProp=shouldNotBePulledIn</argLine>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-failsafe-plugin</artifactId>\n"
                + "        <version>"
                + failsafeVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>-DfailsafeExplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <goals>\n"
                + "              <goal>integration-test</goal>\n"
                + "              <goal>verify</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n",
            "ITSucceed");

    AtomicReference<JavaAgent> detectedJacocoAgent = new AtomicReference<>();
    AtomicReference<String> dedicatedProperty = new AtomicReference<>();
    AtomicReference<String> projectArgLineProperty = new AtomicReference<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile,
            "verify",
            true,
            detectedJacocoAgent,
            dedicatedProperty,
            projectArgLineProperty);

    assertNotNull(dedicatedProperty.get(), "Dedicated JaCoCo argLine property should be set");
    assertNotNull(detectedJacocoAgent.get(), "MavenUtils.getJacocoAgent should detect JaCoCo");

    String forkingLine = findForkingCommandLine(buildOutput);
    assertTrue(buildOutput.contains("TEST JAVA AGENT STARTED"), "Tracer wasn't injected");
    assertTrue(
        forkingLine.contains("-DfailsafeExplicitProp=true"),
        "Explicit Failsafe argLine was not preserved: " + forkingLine);
    assertFalse(
        forkingLine.contains("-DprojectArgLineProp=shouldNotBePulledIn"),
        "Project's own argLine property must not be pulled in: " + forkingLine);
    assertEquals(
        2,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have exactly one JaCoCo agent and one tracer agent: " + forkingLine);
    assertEquals(
        1,
        countOccurrences(forkingLine, "-runtime.jar="),
        "JaCoCo agent should appear exactly once: " + forkingLine);
    assertTrue(
        forkingLine.indexOf("org.jacoco.agent") < forkingLine.indexOf("simple-agent.jar"),
        "JaCoCo agent must precede tracer agent: " + forkingLine);
    assertTrue(
        Files.exists(projectDir.resolve("target/jacoco.exec")),
        "jacoco.exec should be produced by forked Failsafe JVM");
  }

  @ParameterizedTest
  @MethodSource("argLineReferenceCases")
  public void testArgLineReferencingArgLinePropertyDoesNotDuplicateJacoco(
      String surefireArgLine,
      String surefireVersion,
      ComparableVersion minRequiredMavenVersion,
      @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    File pomFile =
        createTempProject(
            projectDir,
            "    <argLine>-DprojectArgLineProp=true</argLine>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + surefireVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>"
                + surefireArgLine
                + "</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    AtomicReference<JavaAgent> detectedJacocoAgent = new AtomicReference<>();
    AtomicReference<String> dedicatedProperty = new AtomicReference<>();
    AtomicReference<String> projectArgLineProperty = new AtomicReference<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile, "test", true, detectedJacocoAgent, dedicatedProperty, projectArgLineProperty);

    assertNotNull(dedicatedProperty.get(), "Dedicated JaCoCo argLine property should be set");
    assertNotNull(detectedJacocoAgent.get(), "MavenUtils.getJacocoAgent should detect JaCoCo");

    String forkingLine = findForkingCommandLine(buildOutput);
    assertTrue(buildOutput.contains("TEST JAVA AGENT STARTED"), "Tracer wasn't injected");
    assertTrue(
        forkingLine.contains("-DprojectArgLineProp=true"),
        "Project argLine property should be preserved: " + forkingLine);
    assertTrue(
        forkingLine.contains("-DexplicitProp=true"),
        "Explicit Surefire argLine was not preserved: " + forkingLine);
    assertEquals(
        2,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have exactly one JaCoCo agent and one tracer agent: " + forkingLine);
    assertEquals(
        1,
        countOccurrences(forkingLine, "-runtime.jar="),
        "JaCoCo agent must not be duplicated when argLine references argLine: " + forkingLine);
    assertTrue(
        forkingLine.indexOf("org.jacoco.agent") < forkingLine.indexOf("simple-agent.jar"),
        "JaCoCo agent must precede tracer agent: " + forkingLine);
    assertTrue(
        Files.exists(projectDir.resolve("target/jacoco.exec")),
        "jacoco.exec should be produced by forked test JVM");
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testProjectConfiguredJacocoIsUnchanged(
      String surefireVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    File pomFile =
        createTempProject(
            projectDir,
            "    <argLine>-DprojectArgLineProp=true</argLine>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + surefireVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{argLine} -DexplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.jacoco</groupId>\n"
                + "        <artifactId>jacoco-maven-plugin</artifactId>\n"
                + "        <version>0.8.11</version>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <id>default-prepare-agent</id>\n"
                + "            <goals>\n"
                + "              <goal>prepare-agent</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n",
            "TestSucceed");

    AtomicReference<JavaAgent> detectedJacocoAgent = new AtomicReference<>();
    AtomicReference<String> dedicatedProperty = new AtomicReference<>();
    AtomicReference<String> projectArgLineProperty = new AtomicReference<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile, "test", true, detectedJacocoAgent, dedicatedProperty, projectArgLineProperty);

    assertNull(
        dedicatedProperty.get(),
        "Dedicated property must not be set when project configures JaCoCo itself");
    assertNotNull(
        detectedJacocoAgent.get(),
        "MavenUtils.getJacocoAgent should detect project-configured JaCoCo");
    assertTrue(
        detectedJacocoAgent.get().getPath().endsWith("org.jacoco.agent-0.8.11-runtime.jar"),
        "Project's own JaCoCo version should be used: " + detectedJacocoAgent.get().getPath());

    String forkingLine = findForkingCommandLine(buildOutput);
    assertTrue(buildOutput.contains("TEST JAVA AGENT STARTED"), "Tracer wasn't injected");
    assertTrue(
        forkingLine.contains("-DprojectArgLineProp=true"),
        "Project argLine property should be preserved: " + forkingLine);
    assertTrue(
        forkingLine.contains("-DexplicitProp=true"),
        "Explicit Surefire argLine was not preserved: " + forkingLine);
    assertEquals(
        2,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have exactly one JaCoCo agent and one tracer agent: " + forkingLine);
    assertEquals(
        1,
        countOccurrences(forkingLine, "-runtime.jar="),
        "Project-configured JaCoCo agent should appear exactly once: " + forkingLine);
    assertTrue(
        forkingLine.contains("org.jacoco.agent-0.8.11-runtime.jar"),
        "Project's own JaCoCo agent should be on fork command line: " + forkingLine);
    assertTrue(
        forkingLine.indexOf("org.jacoco.agent") < forkingLine.indexOf("simple-agent.jar"),
        "JaCoCo agent must precede tracer agent: " + forkingLine);
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testCoverageReportUploadOffDoesNotAddJacoco(
      String surefireVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    File pomFile =
        createTempProject(
            projectDir,
            "    <argLine>-DprojectArgLineProp=shouldNotBePulledIn</argLine>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + surefireVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>-DexplicitArgLineProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    AtomicReference<JavaAgent> detectedJacocoAgent = new AtomicReference<>();
    AtomicReference<String> dedicatedProperty = new AtomicReference<>();
    AtomicReference<String> projectArgLineProperty = new AtomicReference<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile, "test", false, detectedJacocoAgent, dedicatedProperty, projectArgLineProperty);

    assertNull(
        dedicatedProperty.get(),
        "Dedicated JaCoCo property must not be set when coverage report upload is off");
    assertNull(
        detectedJacocoAgent.get(),
        "MavenUtils.getJacocoAgent must return null when coverage report upload is off");

    String forkingLine = findForkingCommandLine(buildOutput);
    assertTrue(buildOutput.contains("TEST JAVA AGENT STARTED"), "Tracer wasn't injected");
    assertTrue(
        forkingLine.contains("-DexplicitArgLineProp=true"),
        "Explicit Surefire argLine was not preserved: " + forkingLine);
    assertFalse(
        forkingLine.contains("-DprojectArgLineProp=shouldNotBePulledIn"),
        "Project's own argLine property must not be pulled in: " + forkingLine);
    assertFalse(
        forkingLine.contains("org.jacoco.agent"),
        "JaCoCo agent must not be injected when coverage report upload is off: " + forkingLine);
    assertFalse(
        Files.exists(projectDir.resolve("target/jacoco.exec")),
        "jacoco.exec should not be created when coverage report upload is off");
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testFailsafeWithPrepareAgentIntegrationDoesNotDuplicateJacoco(
      String pluginVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>-DunitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-failsafe-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{itArgLine} -DfailsafeProp=true</argLine>\n"
                + "        </configuration>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <goals>\n"
                + "              <goal>integration-test</goal>\n"
                + "              <goal>verify</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.jacoco</groupId>\n"
                + "        <artifactId>jacoco-maven-plugin</artifactId>\n"
                + "        <version>0.8.11</version>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <id>prepare-agent-integration</id>\n"
                + "            <goals>\n"
                + "              <goal>prepare-agent-integration</goal>\n"
                + "            </goals>\n"
                + "            <configuration>\n"
                + "              <propertyName>itArgLine</propertyName>\n"
                + "            </configuration>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n",
            "TestSucceed",
            "ITSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile, "verify", true, detectedAgentsByArtifact, new HashMap<>(), new String[0]);

    assertTrue(
        buildOutput.contains("BUILD SUCCESS"),
        "Build must succeed without duplicate JaCoCo startup crash:\n" + buildOutput);

    JavaAgent surefireAgent = detectedAgentsByArtifact.get("maven-surefire-plugin");
    JavaAgent failsafeAgent = detectedAgentsByArtifact.get("maven-failsafe-plugin");
    assertNotNull(surefireAgent, "Surefire should detect tracer-injected JaCoCo");
    assertNotNull(failsafeAgent, "Failsafe should detect prepare-agent-integration JaCoCo");
    assertTrue(
        failsafeAgent.getArguments().contains("jacoco-it.exec"),
        "Failsafe should detect its own jacoco-it.exec agent: " + failsafeAgent.getArguments());

    List<String> forkingLines = findForkingCommandLines(buildOutput);
    assertEquals(2, forkingLines.size(), "Expected Surefire and Failsafe forks: " + forkingLines);

    String surefireFork = forkingLines.get(0);
    assertTrue(surefireFork.contains("-DunitProp=true"), "Surefire fork: " + surefireFork);
    assertEquals(
        2,
        countOccurrences(surefireFork, "-javaagent:"),
        "Surefire should have 1 JaCoCo + 1 tracer agent: " + surefireFork);
    assertEquals(
        1,
        countOccurrences(surefireFork, "-runtime.jar="),
        "Surefire should have 1 JaCoCo agent: " + surefireFork);

    String failsafeFork = forkingLines.get(1);
    assertTrue(failsafeFork.contains("-DfailsafeProp=true"), "Failsafe fork: " + failsafeFork);
    assertFalse(
        failsafeFork.contains("@{itArgLine}"),
        "itArgLine placeholder must be resolved: " + failsafeFork);
    assertEquals(
        2,
        countOccurrences(failsafeFork, "-javaagent:"),
        "Failsafe must not receive a duplicate JaCoCo agent: " + failsafeFork);
    assertEquals(
        1,
        countOccurrences(failsafeFork, "-runtime.jar="),
        "Failsafe must have exactly one JaCoCo agent: " + failsafeFork);
    assertTrue(
        failsafeFork.contains("jacoco-it.exec"),
        "Failsafe should keep prepare-agent-integration's jacoco-it.exec: " + failsafeFork);
    assertTrue(
        failsafeFork.indexOf("org.jacoco.agent") < failsafeFork.indexOf("simple-agent.jar"),
        "JaCoCo agent must precede tracer agent: " + failsafeFork);

    assertTrue(
        Files.exists(projectDir.resolve("target/jacoco.exec")),
        "jacoco.exec should be produced by Surefire");
    assertTrue(
        Files.exists(projectDir.resolve("target/jacoco-it.exec")),
        "jacoco-it.exec should be produced by Failsafe");
  }

  @Test
  public void testFailsafeWithPluginLevelPrepareAgentIntegrationPropertyDoesNotDuplicateJacoco(
      @TempDir Path projectDir) throws Exception {
    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + OLDEST_SUPPORTED_SUREFIRE_VERSION
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>-DunitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-failsafe-plugin</artifactId>\n"
                + "        <version>"
                + OLDEST_SUPPORTED_SUREFIRE_VERSION
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{itArgLine} -DfailsafeProp=true</argLine>\n"
                + "        </configuration>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <goals>\n"
                + "              <goal>integration-test</goal>\n"
                + "              <goal>verify</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.jacoco</groupId>\n"
                + "        <artifactId>jacoco-maven-plugin</artifactId>\n"
                + "        <version>0.8.11</version>\n"
                + "        <configuration>\n"
                + "          <propertyName>itArgLine</propertyName>\n"
                + "        </configuration>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <id>prepare-agent-integration</id>\n"
                + "            <goals>\n"
                + "              <goal>prepare-agent-integration</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n",
            "TestSucceed",
            "ITSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile, "verify", true, detectedAgentsByArtifact, new HashMap<>(), new String[0]);

    assertTrue(
        buildOutput.contains("BUILD SUCCESS"),
        "Build must succeed without colliding in plugin-level itArgLine:\n" + buildOutput);
    List<String> forkingLines = findForkingCommandLines(buildOutput);
    assertEquals(2, forkingLines.size(), "Expected Surefire and Failsafe forks: " + forkingLines);
    assertEquals(
        1,
        countOccurrences(forkingLines.get(0), "-runtime.jar="),
        "Surefire should have 1 JaCoCo agent: " + forkingLines.get(0));
    assertEquals(
        1,
        countOccurrences(forkingLines.get(1), "-runtime.jar="),
        "Failsafe should have 1 JaCoCo agent: " + forkingLines.get(1));
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testExplicitJacocoPropertyNamePreservedWhenSurefireReferencesIt(
      String surefireVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + surefireVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DexplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    Map<String, String> capturedProperties = new HashMap<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile,
            "test",
            true,
            detectedAgentsByArtifact,
            capturedProperties,
            new String[] {"-Djacoco.propertyName=coverageArgs"},
            "coverageArgs",
            MavenProjectConfigurator.JACOCO_ARG_LINE_PROPERTY);

    assertTrue(
        buildOutput.contains("BUILD SUCCESS"),
        "Build must succeed when -Djacoco.propertyName=coverageArgs is used:\n" + buildOutput);
    assertNotNull(
        capturedProperties.get("coverageArgs"),
        "Explicit jacoco.propertyName property should be populated by injected prepare-agent");
    assertNull(
        capturedProperties.get(MavenProjectConfigurator.JACOCO_ARG_LINE_PROPERTY),
        "Dedicated dd.jacoco.argLine must not be used when explicit jacoco.propertyName is set");
    assertNotNull(
        detectedAgentsByArtifact.get("maven-surefire-plugin"),
        "MavenUtils.getJacocoAgent should detect JaCoCo via explicit property");

    String forkingLine = findForkingCommandLine(buildOutput);
    assertFalse(
        forkingLine.contains("@{coverageArgs}"),
        "Unresolved @{coverageArgs} placeholder must not reach the forked JVM: " + forkingLine);
    assertTrue(
        forkingLine.contains("-DexplicitProp=true"),
        "Explicit Surefire argLine was not preserved: " + forkingLine);
    assertEquals(
        2,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have 1 JaCoCo agent + 1 tracer agent: " + forkingLine);
    assertEquals(
        1,
        countOccurrences(forkingLine, "-runtime.jar="),
        "JaCoCo agent should appear exactly once: " + forkingLine);
    assertTrue(
        forkingLine.indexOf("org.jacoco.agent") < forkingLine.indexOf("simple-agent.jar"),
        "JaCoCo agent must precede tracer agent: " + forkingLine);
    assertTrue(
        Files.exists(projectDir.resolve("target/jacoco.exec")),
        "jacoco.exec should be produced by forked test JVM");
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testExplicitJacocoPropertyNameUsedAsFallbackWhenSurefireArgLineOmitsIt(
      String surefireVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    File pomFile =
        createTempProject(
            projectDir,
            "    <coverageArgs>-DpreExistingCoverageProp=shouldNotBePulledIn</coverageArgs>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + surefireVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>-DexplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    Map<String, String> capturedProperties = new HashMap<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile,
            "test",
            true,
            detectedAgentsByArtifact,
            capturedProperties,
            new String[] {"-Djacoco.propertyName=coverageArgs"},
            "coverageArgs",
            MavenProjectConfigurator.JACOCO_ARG_LINE_PROPERTY);

    assertTrue(buildOutput.contains("BUILD SUCCESS"), "Build should succeed:\n" + buildOutput);
    assertNull(
        capturedProperties.get(MavenProjectConfigurator.JACOCO_ARG_LINE_PROPERTY),
        "Dedicated dd.jacoco.argLine must not be used when explicit jacoco.propertyName is set");
    assertNotNull(
        detectedAgentsByArtifact.get("maven-surefire-plugin"),
        "MavenUtils.getJacocoAgent should detect JaCoCo from explicit jacoco.propertyName");

    String forkingLine = findForkingCommandLine(buildOutput);
    assertTrue(
        forkingLine.contains("-DexplicitProp=true"),
        "Explicit Surefire argLine was not preserved: " + forkingLine);
    assertFalse(
        forkingLine.contains("-DpreExistingCoverageProp=shouldNotBePulledIn"),
        "Pre-existing non-JaCoCo flags in coverageArgs must not be pulled in: " + forkingLine);
    assertEquals(
        2,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have 1 JaCoCo agent + 1 tracer agent: " + forkingLine);
    assertEquals(
        1,
        countOccurrences(forkingLine, "-runtime.jar="),
        "JaCoCo agent should appear exactly once: " + forkingLine);
    assertTrue(
        forkingLine.indexOf("org.jacoco.agent") < forkingLine.indexOf("simple-agent.jar"),
        "JaCoCo agent must precede tracer agent: " + forkingLine);
    assertTrue(
        Files.exists(projectDir.resolve("target/jacoco.exec")),
        "jacoco.exec should be produced by forked test JVM");
  }

  @Test
  public void testExplicitJacocoPropertyNameInPomPropertiesPreserved(@TempDir Path projectDir)
      throws Exception {
    File pomFile =
        createTempProject(
            projectDir,
            "    <jacoco.propertyName>coverageArgs</jacoco.propertyName>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + OLDEST_SUPPORTED_SUREFIRE_VERSION
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DexplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    Map<String, String> capturedProperties = new HashMap<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile,
            "test",
            true,
            detectedAgentsByArtifact,
            capturedProperties,
            new String[0],
            "coverageArgs",
            MavenProjectConfigurator.JACOCO_ARG_LINE_PROPERTY);

    assertTrue(buildOutput.contains("BUILD SUCCESS"), "Build should succeed:\n" + buildOutput);
    assertNotNull(capturedProperties.get("coverageArgs"));
    assertNull(capturedProperties.get(MavenProjectConfigurator.JACOCO_ARG_LINE_PROPERTY));
    assertNotNull(detectedAgentsByArtifact.get("maven-surefire-plugin"));

    String forkingLine = findForkingCommandLine(buildOutput);
    assertFalse(forkingLine.contains("@{coverageArgs}"));
    assertEquals(2, countOccurrences(forkingLine, "-javaagent:"));
    assertEquals(1, countOccurrences(forkingLine, "-runtime.jar="));
    assertTrue(Files.exists(projectDir.resolve("target/jacoco.exec")));
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testSharedJacocoPropertyWithPrepareAgentIntegrationKeepsSurefireWorking(
      String pluginVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DunitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-failsafe-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DfailsafeProp=true</argLine>\n"
                + "        </configuration>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <goals>\n"
                + "              <goal>integration-test</goal>\n"
                + "              <goal>verify</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.jacoco</groupId>\n"
                + "        <artifactId>jacoco-maven-plugin</artifactId>\n"
                + "        <version>0.8.11</version>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <id>prepare-agent-integration</id>\n"
                + "            <goals>\n"
                + "              <goal>prepare-agent-integration</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n",
            "TestSucceed",
            "ITSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile,
            "verify",
            true,
            detectedAgentsByArtifact,
            new HashMap<>(),
            new String[] {"-Djacoco.propertyName=coverageArgs"});

    assertTrue(
        buildOutput.contains("BUILD SUCCESS"),
        "Build must succeed when shared jacoco.propertyName is referenced by Surefire and Failsafe:\n"
            + buildOutput);
    assertNotNull(
        detectedAgentsByArtifact.get("maven-surefire-plugin"),
        "Surefire should detect tracer-injected JaCoCo");
    assertNotNull(
        detectedAgentsByArtifact.get("maven-failsafe-plugin"),
        "Failsafe should detect prepare-agent-integration JaCoCo");
    assertTrue(
        detectedAgentsByArtifact
            .get("maven-failsafe-plugin")
            .getArguments()
            .contains("jacoco-it.exec"),
        "Failsafe should keep its jacoco-it.exec agent");

    List<String> forkingLines = findForkingCommandLines(buildOutput);
    assertEquals(2, forkingLines.size(), "Expected Surefire and Failsafe forks: " + forkingLines);

    String surefireFork = forkingLines.get(0);
    assertFalse(
        surefireFork.contains("@{coverageArgs}"),
        "Unresolved @{coverageArgs} must not reach Surefire JVM: " + surefireFork);
    assertTrue(surefireFork.contains("-DunitProp=true"), "Surefire fork: " + surefireFork);
    assertEquals(
        2,
        countOccurrences(surefireFork, "-javaagent:"),
        "Surefire should have 1 JaCoCo + 1 tracer agent: " + surefireFork);
    assertEquals(
        1,
        countOccurrences(surefireFork, "-runtime.jar="),
        "Surefire should have 1 JaCoCo agent: " + surefireFork);
    assertTrue(
        surefireFork.indexOf("org.jacoco.agent") < surefireFork.indexOf("simple-agent.jar"),
        "JaCoCo agent must precede tracer agent: " + surefireFork);

    String failsafeFork = forkingLines.get(1);
    assertFalse(
        failsafeFork.contains("@{coverageArgs}"),
        "Unresolved @{coverageArgs} must not reach Failsafe JVM: " + failsafeFork);
    assertTrue(failsafeFork.contains("-DfailsafeProp=true"), "Failsafe fork: " + failsafeFork);
    assertEquals(
        2,
        countOccurrences(failsafeFork, "-javaagent:"),
        "Failsafe should have 1 JaCoCo + 1 tracer agent: " + failsafeFork);
    assertEquals(
        1,
        countOccurrences(failsafeFork, "-runtime.jar="),
        "Failsafe should have 1 JaCoCo agent: " + failsafeFork);
    assertTrue(
        failsafeFork.contains("jacoco-it.exec"),
        "Failsafe should keep prepare-agent-integration's jacoco-it.exec: " + failsafeFork);

    assertTrue(
        Files.exists(projectDir.resolve("target/jacoco.exec")),
        "jacoco.exec should be produced by Surefire");
    assertTrue(
        Files.exists(projectDir.resolve("target/jacoco-it.exec")),
        "jacoco-it.exec should be produced by Failsafe");
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testPluginLevelJacocoPropertyNameAppliedToInjectedExecution(
      String surefireVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + surefireVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>-DexplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.jacoco</groupId>\n"
                + "        <artifactId>jacoco-maven-plugin</artifactId>\n"
                + "        <version>0.8.11</version>\n"
                + "        <configuration>\n"
                + "          <propertyName>coverageArgs</propertyName>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    Map<String, String> capturedProperties = new HashMap<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile,
            "test",
            true,
            detectedAgentsByArtifact,
            capturedProperties,
            new String[0],
            "coverageArgs",
            "argLine",
            MavenProjectConfigurator.JACOCO_ARG_LINE_PROPERTY);

    assertTrue(buildOutput.contains("BUILD SUCCESS"), "Build should succeed:\n" + buildOutput);
    assertNotNull(
        capturedProperties.get("coverageArgs"),
        "Plugin-level propertyName must be populated by injected prepare-agent");
    assertNull(
        capturedProperties.get("argLine"),
        "Default argLine must not be populated when plugin-level propertyName is configured");
    assertNull(
        capturedProperties.get(MavenProjectConfigurator.JACOCO_ARG_LINE_PROPERTY),
        "Dedicated dd.jacoco.argLine must not be used when plugin-level propertyName is set");
    assertNotNull(
        detectedAgentsByArtifact.get("maven-surefire-plugin"),
        "MavenUtils.getJacocoAgent should detect JaCoCo from plugin-level propertyName");

    String forkingLine = findForkingCommandLine(buildOutput);
    assertTrue(forkingLine.contains("-DexplicitProp=true"), "Surefire fork: " + forkingLine);
    assertEquals(
        2,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have 1 JaCoCo + 1 tracer agent: " + forkingLine);
    assertEquals(
        1,
        countOccurrences(forkingLine, "-runtime.jar="),
        "JaCoCo agent should appear exactly once: " + forkingLine);
    assertTrue(
        forkingLine.indexOf("org.jacoco.agent") < forkingLine.indexOf("simple-agent.jar"),
        "JaCoCo agent must precede tracer agent: " + forkingLine);
    assertTrue(
        Files.exists(projectDir.resolve("target/jacoco.exec")),
        "jacoco.exec should be produced by forked test JVM");
  }

  @Test
  public void testSystemPropertyJacocoPropertyNameOverridesPomProperty(@TempDir Path projectDir)
      throws Exception {
    File pomFile =
        createTempProject(
            projectDir,
            "    <jacoco.propertyName>pomArgs</jacoco.propertyName>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + OLDEST_SUPPORTED_SUREFIRE_VERSION
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>-DexplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    Map<String, String> capturedProperties = new HashMap<>();

    String previous = System.getProperty("jacoco.propertyName");
    System.setProperty("jacoco.propertyName", "systemArgs");
    try {
      String buildOutput =
          runMavenWithJacocoAndTracer(
              pomFile,
              "test",
              true,
              detectedAgentsByArtifact,
              capturedProperties,
              new String[0],
              "systemArgs",
              "pomArgs");

      assertTrue(buildOutput.contains("BUILD SUCCESS"), "Build should succeed:\n" + buildOutput);
      assertNotNull(
          capturedProperties.get("systemArgs"),
          "JVM system property jacoco.propertyName should take precedence over POM property");
      assertNull(
          capturedProperties.get("pomArgs"),
          "POM jacoco.propertyName must not be populated when overridden by JVM system property");
      assertNotNull(
          detectedAgentsByArtifact.get("maven-surefire-plugin"),
          "MavenUtils.getJacocoAgent should detect JaCoCo via JVM system propertyName");

      String forkingLine = findForkingCommandLine(buildOutput);
      assertEquals(2, countOccurrences(forkingLine, "-javaagent:"));
      assertEquals(1, countOccurrences(forkingLine, "-runtime.jar="));
      assertTrue(Files.exists(projectDir.resolve("target/jacoco.exec")));
    } finally {
      if (previous == null) {
        System.clearProperty("jacoco.propertyName");
      } else {
        System.setProperty("jacoco.propertyName", previous);
      }
    }
  }

  @Test
  public void testUnrelatedAgentInJacocoDirectoryDoesNotSuppressJacocoInjection(
      @TempDir Path projectDir) throws Exception {
    Path toolsDir = projectDir.resolve("jacoco-demo/tools");
    Files.createDirectories(toolsDir);
    Path otherAgentJar = toolsDir.resolve("other-agent.jar");
    Files.copy(
        new File(MavenUtilsTest.class.getResource("simple-agent.jar").toURI()).toPath(),
        otherAgentJar);

    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + OLDEST_SUPPORTED_SUREFIRE_VERSION
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>-javaagent:"
                + otherAgentJar.toAbsolutePath()
                + " -DexplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    AtomicReference<JavaAgent> detectedJacocoAgent = new AtomicReference<>();
    AtomicReference<String> dedicatedProperty = new AtomicReference<>();
    AtomicReference<String> projectArgLineProperty = new AtomicReference<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile, "test", true, detectedJacocoAgent, dedicatedProperty, projectArgLineProperty);

    assertTrue(buildOutput.contains("BUILD SUCCESS"), "Build should succeed:\n" + buildOutput);
    assertNotNull(detectedJacocoAgent.get(), "JaCoCo agent should still be detected");
    assertTrue(
        detectedJacocoAgent.get().getPath().contains("org.jacoco.agent"),
        "Detected agent must be JaCoCo, not other-agent.jar: "
            + detectedJacocoAgent.get().getPath());

    String forkingLine = findForkingCommandLine(buildOutput);
    assertEquals(
        3,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have other-agent.jar, JaCoCo agent, and tracer agent: " + forkingLine);
    assertEquals(
        1,
        countOccurrences(forkingLine, "-runtime.jar="),
        "JaCoCo agent must not be skipped when unrelated agent resides in a jacoco* directory: "
            + forkingLine);
    assertTrue(
        forkingLine.indexOf("org.jacoco.agent") < forkingLine.indexOf("simple-agent.jar"),
        "JaCoCo agent must precede tracer agent: " + forkingLine);
    assertTrue(
        Files.exists(projectDir.resolve("target/jacoco.exec")),
        "jacoco.exec should be produced by forked test JVM");
  }

  public static Stream<Arguments> cliSharedPropertyCases() {
    return Stream.of(
        Arguments.of("", OLDEST_SUPPORTED_SUREFIRE_VERSION, MAVEN_3_0_0),
        Arguments.of("-DcliCoverageProp=true", OLDEST_SUPPORTED_SUREFIRE_VERSION, MAVEN_3_0_0),
        Arguments.of("", getLatestMavenSurefireVersion(), MAVEN_3_6_3),
        Arguments.of("-DcliCoverageProp=true", getLatestMavenSurefireVersion(), MAVEN_3_6_3));
  }

  @ParameterizedTest
  @MethodSource("cliSharedPropertyCases")
  public void testSharedJacocoPropertySuppliedOnlyOnCommandLineKeepsSurefireWorking(
      String cliCoverageArgsValue,
      String pluginVersion,
      ComparableVersion minRequiredMavenVersion,
      @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DunitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-failsafe-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DfailsafeProp=true</argLine>\n"
                + "        </configuration>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <goals>\n"
                + "              <goal>integration-test</goal>\n"
                + "              <goal>verify</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.jacoco</groupId>\n"
                + "        <artifactId>jacoco-maven-plugin</artifactId>\n"
                + "        <version>0.8.11</version>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <id>prepare-agent-integration</id>\n"
                + "            <goals>\n"
                + "              <goal>prepare-agent-integration</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n",
            "TestSucceed",
            "ITSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    String previousCoverageArgs = System.getProperty("coverageArgs");
    try {
      String buildOutput =
          runMavenWithJacocoAndTracer(
              pomFile,
              "verify",
              true,
              detectedAgentsByArtifact,
              new HashMap<>(),
              new String[] {
                "-Djacoco.propertyName=coverageArgs", "-DcoverageArgs=" + cliCoverageArgsValue
              });

      assertTrue(
          buildOutput.contains("BUILD SUCCESS"),
          "Build must succeed when shared property is supplied only on CLI:\n" + buildOutput);
      assertNotNull(
          detectedAgentsByArtifact.get("maven-surefire-plugin"),
          "Surefire should detect tracer-injected JaCoCo");
      assertNotNull(
          detectedAgentsByArtifact.get("maven-failsafe-plugin"),
          "Failsafe should detect prepare-agent-integration JaCoCo");

      List<String> forkingLines = findForkingCommandLines(buildOutput);
      assertEquals(2, forkingLines.size(), "Expected Surefire and Failsafe forks: " + forkingLines);

      String surefireFork = forkingLines.get(0);
      assertFalse(
          surefireFork.contains("@{coverageArgs}"),
          "Unresolved @{coverageArgs} must not reach Surefire JVM: " + surefireFork);
      assertTrue(surefireFork.contains("-DunitProp=true"), "Surefire fork: " + surefireFork);
      if (!cliCoverageArgsValue.isEmpty()) {
        assertTrue(
            surefireFork.contains(cliCoverageArgsValue),
            "CLI coverageArgs value should be preserved in Surefire fork: " + surefireFork);
      }
      assertEquals(
          2,
          countOccurrences(surefireFork, "-javaagent:"),
          "Surefire should have 1 JaCoCo + 1 tracer agent: " + surefireFork);
      assertEquals(
          1,
          countOccurrences(surefireFork, "-runtime.jar="),
          "Surefire should have 1 JaCoCo agent: " + surefireFork);

      String failsafeFork = forkingLines.get(1);
      assertFalse(
          failsafeFork.contains("@{coverageArgs}"),
          "Unresolved @{coverageArgs} must not reach Failsafe JVM: " + failsafeFork);
      assertTrue(failsafeFork.contains("-DfailsafeProp=true"), "Failsafe fork: " + failsafeFork);
      assertEquals(
          2,
          countOccurrences(failsafeFork, "-javaagent:"),
          "Failsafe should have 1 JaCoCo + 1 tracer agent: " + failsafeFork);
      assertEquals(
          1,
          countOccurrences(failsafeFork, "-runtime.jar="),
          "Failsafe should have 1 JaCoCo agent: " + failsafeFork);
      assertTrue(
          failsafeFork.contains("jacoco-it.exec"),
          "Failsafe should keep prepare-agent-integration's jacoco-it.exec: " + failsafeFork);
      assertTrue(Files.exists(projectDir.resolve("target/jacoco.exec")));
      assertTrue(Files.exists(projectDir.resolve("target/jacoco-it.exec")));
    } finally {
      if (previousCoverageArgs == null) {
        System.clearProperty("coverageArgs");
      } else {
        System.setProperty("coverageArgs", previousCoverageArgs);
      }
    }
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testSharedJacocoPropertyWithCliJacocoAgentDoesNotDuplicateFailsafeAgent(
      String pluginVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    Path cliJacocoJar = projectDir.resolve("custom-agents/cli-jacoco-agent.jar");
    createExecutableJacocoAgentJar(cliJacocoJar, projectDir.resolve("agent-build"));

    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DunitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-failsafe-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DfailsafeProp=true</argLine>\n"
                + "        </configuration>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <goals>\n"
                + "              <goal>integration-test</goal>\n"
                + "              <goal>verify</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.jacoco</groupId>\n"
                + "        <artifactId>jacoco-maven-plugin</artifactId>\n"
                + "        <version>0.8.11</version>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <id>prepare-agent-integration</id>\n"
                + "            <goals>\n"
                + "              <goal>prepare-agent-integration</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n",
            "TestSucceed",
            "ITSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    String cliAgentArg = "-javaagent:" + cliJacocoJar.toAbsolutePath() + "=destfile=cli.exec";
    String previousCoverageArgs = System.getProperty("coverageArgs");
    try {
      String buildOutput =
          runMavenWithJacocoAndTracer(
              pomFile,
              "verify",
              true,
              detectedAgentsByArtifact,
              new HashMap<>(),
              new String[] {
                "-Djacoco.propertyName=coverageArgs",
                "-DcoverageArgs=" + cliAgentArg + " -DcliCoverageProp=true"
              });

      assertTrue(
          buildOutput.contains("BUILD SUCCESS"),
          "Build must succeed without duplicating JaCoCo on Failsafe:\n" + buildOutput);

      JavaAgent surefireAgent = detectedAgentsByArtifact.get("maven-surefire-plugin");
      assertNotNull(surefireAgent, "Surefire should detect CLI-supplied JaCoCo agent");
      assertEquals(cliJacocoJar.toAbsolutePath().toString(), surefireAgent.getPath());
      assertEquals("destfile=cli.exec", surefireAgent.getArguments());

      JavaAgent failsafeAgent = detectedAgentsByArtifact.get("maven-failsafe-plugin");
      assertNotNull(failsafeAgent, "Failsafe should detect prepare-agent-integration JaCoCo");
      assertTrue(
          failsafeAgent.getPath().endsWith("-runtime.jar"),
          "Failsafe should use prepare-agent-integration's JaCoCo jar: " + failsafeAgent.getPath());

      List<String> forkingLines = findForkingCommandLines(buildOutput);
      assertEquals(2, forkingLines.size(), "Expected Surefire and Failsafe forks: " + forkingLines);

      String surefireFork = forkingLines.get(0);
      assertFalse(surefireFork.contains("@{coverageArgs}"), "Surefire fork: " + surefireFork);
      assertTrue(surefireFork.contains("-DcliCoverageProp=true"), "Surefire fork: " + surefireFork);
      assertTrue(surefireFork.contains("cli-jacoco-agent.jar"), "Surefire fork: " + surefireFork);
      assertEquals(
          2,
          countOccurrences(surefireFork, "-javaagent:"),
          "Surefire should have only CLI JaCoCo + tracer agent: " + surefireFork);
      assertEquals(
          0,
          countOccurrences(surefireFork, "-runtime.jar="),
          "Surefire must not receive a duplicate tracer JaCoCo agent: " + surefireFork);

      String failsafeFork = forkingLines.get(1);
      assertFalse(failsafeFork.contains("@{coverageArgs}"), "Failsafe fork: " + failsafeFork);
      assertTrue(failsafeFork.contains("-DfailsafeProp=true"), "Failsafe fork: " + failsafeFork);
      assertTrue(
          failsafeFork.contains("-DcliCoverageProp=true"),
          "Ordinary CLI flags in shared property must still reach Failsafe: " + failsafeFork);
      assertFalse(
          failsafeFork.contains("cli-jacoco-agent.jar"),
          "CLI JaCoCo agent must not leak into prepare-agent-integration / Failsafe: "
              + failsafeFork);
      assertEquals(
          2,
          countOccurrences(failsafeFork, "-javaagent:"),
          "Failsafe should have only prepare-agent-integration JaCoCo + tracer agent: "
              + failsafeFork);
      assertEquals(
          1,
          countOccurrences(failsafeFork, "-runtime.jar="),
          "Failsafe should have 1 JaCoCo agent: " + failsafeFork);
      assertTrue(
          failsafeFork.contains("jacoco-it.exec"),
          "Failsafe should keep prepare-agent-integration's jacoco-it.exec: " + failsafeFork);
      assertTrue(Files.exists(projectDir.resolve("target/jacoco-it.exec")));
    } finally {
      if (previousCoverageArgs == null) {
        System.clearProperty("coverageArgs");
      } else {
        System.setProperty("coverageArgs", previousCoverageArgs);
      }
    }
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testSharedCliOrdinaryFlagsArePreservedInBothSurefireAndFailsafe(
      String pluginVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DunitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-failsafe-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DfailsafeProp=true</argLine>\n"
                + "        </configuration>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <goals>\n"
                + "              <goal>integration-test</goal>\n"
                + "              <goal>verify</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.jacoco</groupId>\n"
                + "        <artifactId>jacoco-maven-plugin</artifactId>\n"
                + "        <version>0.8.11</version>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <id>prepare-agent-integration</id>\n"
                + "            <goals>\n"
                + "              <goal>prepare-agent-integration</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n",
            "TestSucceed",
            "ITSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    String previousCoverageArgs = System.getProperty("coverageArgs");
    try {
      String buildOutput =
          runMavenWithJacocoAndTracer(
              pomFile,
              "verify",
              true,
              detectedAgentsByArtifact,
              new HashMap<>(),
              new String[] {
                "-Djacoco.propertyName=coverageArgs",
                "-DcoverageArgs=-DcliOrdinaryFlag=true -Xmx256m"
              });

      assertTrue(buildOutput.contains("BUILD SUCCESS"), "Build must succeed:\n" + buildOutput);
      assertNotNull(detectedAgentsByArtifact.get("maven-surefire-plugin"));
      assertNotNull(detectedAgentsByArtifact.get("maven-failsafe-plugin"));

      List<String> forkingLines = findForkingCommandLines(buildOutput);
      assertEquals(2, forkingLines.size(), "Expected Surefire and Failsafe forks: " + forkingLines);

      String surefireFork = forkingLines.get(0);
      assertFalse(surefireFork.contains("@{coverageArgs}"), "Surefire fork: " + surefireFork);
      assertTrue(
          surefireFork.contains("-DcliOrdinaryFlag=true"),
          "Surefire should receive CLI flags: " + surefireFork);
      assertTrue(
          surefireFork.contains("-Xmx256m"), "Surefire should receive -Xmx256m: " + surefireFork);
      assertEquals(
          1,
          countOccurrences(surefireFork, "-runtime.jar="),
          "Surefire should have 1 injected JaCoCo agent: " + surefireFork);

      String failsafeFork = forkingLines.get(1);
      assertFalse(failsafeFork.contains("@{coverageArgs}"), "Failsafe fork: " + failsafeFork);
      assertTrue(
          failsafeFork.contains("-DcliOrdinaryFlag=true"),
          "Failsafe should preserve CLI flags after prepare-agent-integration: " + failsafeFork);
      assertTrue(
          failsafeFork.contains("-Xmx256m"),
          "Failsafe should preserve -Xmx256m after prepare-agent-integration: " + failsafeFork);
      assertEquals(
          1,
          countOccurrences(failsafeFork, "-runtime.jar="),
          "Failsafe should have 1 JaCoCo agent: " + failsafeFork);
      assertTrue(
          failsafeFork.contains("jacoco-it.exec"),
          "Failsafe should keep prepare-agent-integration's jacoco-it.exec: " + failsafeFork);
    } finally {
      if (previousCoverageArgs == null) {
        System.clearProperty("coverageArgs");
      } else {
        System.setProperty("coverageArgs", previousCoverageArgs);
      }
    }
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testRenamedRelativeJacocoAgentInCustomWorkingDirectoryIsDetectedAndNotDuplicated(
      String surefireVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    Path forkWorkingDir = projectDir.resolve("fork-workdir");
    Path renamedAgentJar = forkWorkingDir.resolve("jacoco/coverage-agent.jar");
    createExecutableJacocoAgentJar(renamedAgentJar, projectDir.resolve("agent-build"));

    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + surefireVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <workingDirectory>fork-workdir</workingDirectory>\n"
                + "          <argLine>-javaagent:jacoco/coverage-agent.jar=destfile=custom.exec -DexplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    AtomicReference<JavaAgent> detectedJacocoAgent = new AtomicReference<>();
    AtomicReference<String> dedicatedProperty = new AtomicReference<>();
    AtomicReference<String> projectArgLineProperty = new AtomicReference<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile, "test", true, detectedJacocoAgent, dedicatedProperty, projectArgLineProperty);

    assertTrue(buildOutput.contains("BUILD SUCCESS"), "Build should succeed:\n" + buildOutput);
    assertNotNull(
        detectedJacocoAgent.get(),
        "MavenUtils.getJacocoAgent must detect renamed relative JaCoCo agent in custom workingDirectory");
    assertEquals("jacoco/coverage-agent.jar", detectedJacocoAgent.get().getPath());
    assertEquals("destfile=custom.exec", detectedJacocoAgent.get().getArguments());

    String forkingLine = findForkingCommandLine(buildOutput);
    assertTrue(buildOutput.contains("TEST JAVA AGENT STARTED"), "Tracer wasn't injected");
    assertEquals(
        2,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have only the existing renamed JaCoCo agent and tracer agent: "
            + forkingLine);
    assertEquals(
        0,
        countOccurrences(forkingLine, "-runtime.jar="),
        "Tracer must not inject a duplicate JaCoCo agent when renamed relative agent exists in fork workingDirectory: "
            + forkingLine);
  }

  public static Stream<Arguments> numberedForkDirSurefirePluginVersions() {
    // ${surefire.forkNumber} substitution in workingDirectory was introduced after Surefire 2.17
    return Stream.of(
        Arguments.of("2.21.0", MAVEN_3_0_0),
        Arguments.of(getLatestMavenSurefireVersion(), MAVEN_3_6_3));
  }

  @ParameterizedTest
  @MethodSource("numberedForkDirSurefirePluginVersions")
  public void testRenamedRelativeJacocoAgentInNumberedForkDirectoryIsDetectedAndNotDuplicated(
      String surefireVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    Path forkWorkingDir = projectDir.resolve("target/fork-1");
    Path renamedAgentJar = forkWorkingDir.resolve("coverage-agent.jar");
    createExecutableJacocoAgentJar(renamedAgentJar, projectDir.resolve("agent-build"));

    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + surefireVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <workingDirectory>target/fork-${surefire.forkNumber}</workingDirectory>\n"
                + "          <argLine>-javaagent:coverage-agent.jar=destfile=custom.exec -DexplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    AtomicReference<JavaAgent> detectedJacocoAgent = new AtomicReference<>();
    AtomicReference<String> dedicatedProperty = new AtomicReference<>();
    AtomicReference<String> projectArgLineProperty = new AtomicReference<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile, "test", true, detectedJacocoAgent, dedicatedProperty, projectArgLineProperty);

    assertTrue(buildOutput.contains("BUILD SUCCESS"), "Build should succeed:\n" + buildOutput);
    assertNotNull(
        detectedJacocoAgent.get(),
        "MavenUtils.getJacocoAgent must detect renamed relative JaCoCo agent in numbered fork workingDirectory");
    assertEquals("coverage-agent.jar", detectedJacocoAgent.get().getPath());
    assertEquals("destfile=custom.exec", detectedJacocoAgent.get().getArguments());

    String forkingLine = findForkingCommandLine(buildOutput);
    assertTrue(buildOutput.contains("TEST JAVA AGENT STARTED"), "Tracer wasn't injected");
    assertEquals(
        2,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have only the existing renamed JaCoCo agent and tracer agent: "
            + forkingLine);
    assertEquals(
        0,
        countOccurrences(forkingLine, "-runtime.jar="),
        "Tracer must not inject a duplicate JaCoCo agent for numbered fork workingDirectory: "
            + forkingLine);
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testRenamedRelativeJacocoAgentInNormalizedRelativeWorkingDirIsNotDuplicated(
      String surefireVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    Path renamedAgentJar = projectDir.resolve("jacoco/coverage-agent.jar");
    createExecutableJacocoAgentJar(renamedAgentJar, projectDir.resolve("agent-build"));
    assertFalse(
        Files.exists(projectDir.resolve("unused")),
        "unused directory must remain absent to verify Maven-style path normalization");

    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + surefireVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <workingDirectory>unused/..</workingDirectory>\n"
                + "          <argLine>-javaagent:jacoco/coverage-agent.jar=destfile=custom.exec -DexplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    AtomicReference<JavaAgent> detectedJacocoAgent = new AtomicReference<>();
    AtomicReference<String> dedicatedProperty = new AtomicReference<>();
    AtomicReference<String> projectArgLineProperty = new AtomicReference<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile, "test", true, detectedJacocoAgent, dedicatedProperty, projectArgLineProperty);

    assertTrue(buildOutput.contains("BUILD SUCCESS"), "Build should succeed:\n" + buildOutput);
    assertNotNull(
        detectedJacocoAgent.get(),
        "MavenUtils.getJacocoAgent must normalize relative workingDirectory before resolving agent JAR");
    assertEquals("jacoco/coverage-agent.jar", detectedJacocoAgent.get().getPath());
    assertEquals("destfile=custom.exec", detectedJacocoAgent.get().getArguments());

    String forkingLine = findForkingCommandLine(buildOutput);
    assertTrue(buildOutput.contains("TEST JAVA AGENT STARTED"), "Tracer wasn't injected");
    assertEquals(
        2,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have only the existing renamed JaCoCo agent and tracer agent: "
            + forkingLine);
    assertEquals(
        0,
        countOccurrences(forkingLine, "-runtime.jar="),
        "Tracer must not inject a duplicate JaCoCo agent when normalized workingDirectory resolves to basedir: "
            + forkingLine);
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testRenamedRelativeJacocoAgentThroughSymlinkParentIsDetectedAndNotDuplicated(
      String surefireVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    Path realRoot = projectDir.resolve("real");
    Path realSub = realRoot.resolve("sub");
    Files.createDirectories(realSub);
    createExecutableJacocoAgentJar(
        realRoot.resolve("coverage-agent.jar"), projectDir.resolve("agent-build"));
    Path symlink = projectDir.resolve("link");
    try {
      Files.createSymbolicLink(symlink, realSub);
    } catch (UnsupportedOperationException | IOException e) {
      assumeTrue(false, "Filesystem does not support symlinks: " + e.getMessage());
    }

    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + surefireVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>-javaagent:link/../coverage-agent.jar=destfile=custom.exec -DexplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    AtomicReference<JavaAgent> detectedJacocoAgent = new AtomicReference<>();
    AtomicReference<String> dedicatedProperty = new AtomicReference<>();
    AtomicReference<String> projectArgLineProperty = new AtomicReference<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile, "test", true, detectedJacocoAgent, dedicatedProperty, projectArgLineProperty);

    assertTrue(buildOutput.contains("BUILD SUCCESS"), "Build should succeed:\n" + buildOutput);
    assertNotNull(
        detectedJacocoAgent.get(),
        "MavenUtils.getJacocoAgent must preserve symlink resolution when inspecting relative agent JAR");
    assertEquals("link/../coverage-agent.jar", detectedJacocoAgent.get().getPath());
    assertEquals("destfile=custom.exec", detectedJacocoAgent.get().getArguments());

    String forkingLine = findForkingCommandLine(buildOutput);
    assertTrue(buildOutput.contains("TEST JAVA AGENT STARTED"), "Tracer wasn't injected");
    assertEquals(
        2,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have only the existing renamed JaCoCo agent and tracer agent: "
            + forkingLine);
    assertEquals(
        0,
        countOccurrences(forkingLine, "-runtime.jar="),
        "Tracer must not inject a duplicate JaCoCo agent when symlink traversal reaches renamed JaCoCo JAR: "
            + forkingLine);
  }

  @ParameterizedTest
  @MethodSource("numberedForkDirSurefirePluginVersions")
  public void testStaleInactiveForkJacocoJarDoesNotSuppressCoverageInSerialBuild(
      String surefireVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    Path activeForkDir = projectDir.resolve("target/fork-1");
    Path staleForkDir = projectDir.resolve("target/fork-2");
    createExecutableAgentJar(
        activeForkDir.resolve("coverage-agent.jar"),
        projectDir.resolve("other-agent-build"),
        "com.example",
        "TestOtherPreMain");
    createExecutableJacocoAgentJar(
        staleForkDir.resolve("coverage-agent.jar"), projectDir.resolve("jacoco-agent-build"));

    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + surefireVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <workingDirectory>target/fork-${surefire.forkNumber}</workingDirectory>\n"
                + "          <argLine>-javaagent:coverage-agent.jar -DexplicitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n",
            "TestSucceed");

    AtomicReference<JavaAgent> detectedJacocoAgent = new AtomicReference<>();
    AtomicReference<String> dedicatedProperty = new AtomicReference<>();
    AtomicReference<String> projectArgLineProperty = new AtomicReference<>();

    String buildOutput =
        runMavenWithJacocoAndTracer(
            pomFile, "test", true, detectedJacocoAgent, dedicatedProperty, projectArgLineProperty);

    assertTrue(buildOutput.contains("BUILD SUCCESS"), "Build should succeed:\n" + buildOutput);
    assertNotNull(
        detectedJacocoAgent.get(),
        "Tracer-injected JaCoCo must be detected when active fork-1 loads an unrelated agent");
    assertTrue(
        detectedJacocoAgent.get().getPath().endsWith("-runtime.jar"),
        "Expected tracer-injected JaCoCo agent rather than unrelated fork-1 agent: "
            + detectedJacocoAgent.get().getPath());

    String forkingLine = findForkingCommandLine(buildOutput);
    assertTrue(buildOutput.contains("TEST JAVA AGENT STARTED"), "Tracer wasn't injected");
    assertEquals(
        3,
        countOccurrences(forkingLine, "-javaagent:"),
        "Forked JVM should have fork-1 unrelated agent + tracer-injected JaCoCo + tracer agent: "
            + forkingLine);
    assertEquals(
        1,
        countOccurrences(forkingLine, "-runtime.jar="),
        "Stale JaCoCo JAR in inactive fork-2 must not suppress JaCoCo injection in serial build: "
            + forkingLine);
    assertTrue(
        Files.exists(projectDir.resolve("target/jacoco.exec")),
        "JaCoCo coverage report must be produced for serial build");
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testSharedJacocoPropertyWithRelativeCliAgentAcrossDifferentWorkingDirs(
      String pluginVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    Path surefireDir = projectDir.resolve("surefire-work");
    Path failsafeDir = projectDir.resolve("failsafe-work");
    Files.createDirectories(failsafeDir);
    createExecutableJacocoAgentJar(
        surefireDir.resolve("tools/coverage-agent.jar"), projectDir.resolve("agent-build"));

    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <workingDirectory>surefire-work</workingDirectory>\n"
                + "          <argLine>@{coverageArgs} -DunitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-failsafe-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <workingDirectory>failsafe-work</workingDirectory>\n"
                + "          <argLine>@{coverageArgs} -DfailsafeProp=true</argLine>\n"
                + "        </configuration>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <goals>\n"
                + "              <goal>integration-test</goal>\n"
                + "              <goal>verify</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.jacoco</groupId>\n"
                + "        <artifactId>jacoco-maven-plugin</artifactId>\n"
                + "        <version>0.8.11</version>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <id>prepare-agent-integration</id>\n"
                + "            <goals>\n"
                + "              <goal>prepare-agent-integration</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n",
            "TestSucceed",
            "ITSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    String previousCoverageArgs = System.getProperty("coverageArgs");
    try {
      String buildOutput =
          runMavenWithJacocoAndTracer(
              pomFile,
              "verify",
              true,
              detectedAgentsByArtifact,
              new HashMap<>(),
              new String[] {
                "-Djacoco.propertyName=coverageArgs",
                "-DcoverageArgs=-javaagent:tools/coverage-agent.jar=destfile=cli.exec -DcliProp=true"
              });

      assertTrue(
          buildOutput.contains("BUILD SUCCESS"),
          "Build must succeed when Surefire and Failsafe have different working directories:\n"
              + buildOutput);

      List<String> forkingLines = findForkingCommandLines(buildOutput);
      assertEquals(2, forkingLines.size(), "Expected Surefire and Failsafe forks: " + forkingLines);

      String surefireFork = forkingLines.get(0);
      assertTrue(surefireFork.contains("tools/coverage-agent.jar"), "Surefire: " + surefireFork);
      assertTrue(surefireFork.contains("-DcliProp=true"), "Surefire: " + surefireFork);
      assertEquals(2, countOccurrences(surefireFork, "-javaagent:"), "Surefire: " + surefireFork);

      String failsafeFork = forkingLines.get(1);
      assertFalse(
          failsafeFork.contains("coverage-agent.jar"),
          "Relative CLI JaCoCo agent from Surefire dir must be stripped from Failsafe: "
              + failsafeFork);
      assertTrue(
          failsafeFork.contains("-DcliProp=true"),
          "Ordinary CLI flags must still reach Failsafe: " + failsafeFork);
      assertEquals(2, countOccurrences(failsafeFork, "-javaagent:"), "Failsafe: " + failsafeFork);
      assertEquals(1, countOccurrences(failsafeFork, "-runtime.jar="), "Failsafe: " + failsafeFork);
      assertTrue(Files.exists(projectDir.resolve("target/jacoco-it.exec")));
    } finally {
      if (previousCoverageArgs == null) {
        System.clearProperty("coverageArgs");
      } else {
        System.setProperty("coverageArgs", previousCoverageArgs);
      }
    }
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testSharedJacocoPropertyWithQuotedCliAgentIsFilteredFromFailsafe(
      String pluginVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    Path spacedDir = projectDir.resolve("agent dir with spaces");
    Path cliJacocoJar = spacedDir.resolve("coverage-agent.jar");
    createExecutableJacocoAgentJar(cliJacocoJar, projectDir.resolve("agent-build"));

    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DunitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-failsafe-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DfailsafeProp=true</argLine>\n"
                + "        </configuration>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <goals>\n"
                + "              <goal>integration-test</goal>\n"
                + "              <goal>verify</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.jacoco</groupId>\n"
                + "        <artifactId>jacoco-maven-plugin</artifactId>\n"
                + "        <version>0.8.11</version>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <id>prepare-agent-integration</id>\n"
                + "            <goals>\n"
                + "              <goal>prepare-agent-integration</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n",
            "TestSucceed",
            "ITSucceed");

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    String quotedCliAgent =
        "-javaagent:\"" + cliJacocoJar.toAbsolutePath() + "=destfile=cli.exec\"";
    String previousCoverageArgs = System.getProperty("coverageArgs");
    try {
      String buildOutput =
          runMavenWithJacocoAndTracer(
              pomFile,
              "verify",
              true,
              detectedAgentsByArtifact,
              new HashMap<>(),
              new String[] {
                "-Djacoco.propertyName=coverageArgs",
                "-DcoverageArgs=" + quotedCliAgent + " -DcliQuotedProp=true"
              });

      assertTrue(
          buildOutput.contains("BUILD SUCCESS"),
          "Build must succeed with partially quoted CLI JaCoCo agent:\n" + buildOutput);

      List<String> forkingLines = findForkingCommandLines(buildOutput);
      assertEquals(2, forkingLines.size(), "Expected Surefire and Failsafe forks: " + forkingLines);

      String surefireFork = forkingLines.get(0);
      assertTrue(surefireFork.contains("coverage-agent.jar"), "Surefire: " + surefireFork);
      assertEquals(2, countOccurrences(surefireFork, "-javaagent:"), "Surefire: " + surefireFork);

      String failsafeFork = forkingLines.get(1);
      assertFalse(
          failsafeFork.contains("coverage-agent.jar"),
          "Quoted CLI JaCoCo agent must be filtered out of Failsafe: " + failsafeFork);
      assertTrue(
          failsafeFork.contains("-DcliQuotedProp=true"),
          "Ordinary CLI flags must remain in Failsafe: " + failsafeFork);
      assertEquals(2, countOccurrences(failsafeFork, "-javaagent:"), "Failsafe: " + failsafeFork);
      assertTrue(Files.exists(projectDir.resolve("target/jacoco-it.exec")));
    } finally {
      if (previousCoverageArgs == null) {
        System.clearProperty("coverageArgs");
      } else {
        System.setProperty("coverageArgs", previousCoverageArgs);
      }
    }
  }

  @ParameterizedTest
  @MethodSource("oldestAndNewestSurefirePluginVersions")
  public void testSharedJacocoPropertyWithJvmArgFileCliJacocoAgentIsFilteredFromFailsafe(
      String pluginVersion, ComparableVersion minRequiredMavenVersion, @TempDir Path projectDir)
      throws Exception {
    assumeMavenVersion(minRequiredMavenVersion);
    assumeTrue(
        isJavaVersionAtLeast9(),
        "JDK 9+ is required for java launcher @argfile support in forked test JVMs");
    Path cliJacocoJar = projectDir.resolve("tools/coverage-agent.jar");
    createExecutableJacocoAgentJar(cliJacocoJar, projectDir.resolve("agent-build"));
    Files.write(
        projectDir.resolve("jvm.args"),
        ("# CLI JVM argfile\n"
                + "-javaagent:tools/coverage-agent.jar=destfile=cli.exec\n"
                + "-DfromArgFile=true\n"
                + "-Ddb.password=s3cr3t-credential\n")
            .getBytes(StandardCharsets.UTF_8));

    File pomFile =
        createTempProject(
            projectDir,
            "",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DunitProp=true</argLine>\n"
                + "        </configuration>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-failsafe-plugin</artifactId>\n"
                + "        <version>"
                + pluginVersion
                + "</version>\n"
                + "        <configuration>\n"
                + "          <argLine>@{coverageArgs} -DfailsafeProp=true</argLine>\n"
                + "        </configuration>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <goals>\n"
                + "              <goal>integration-test</goal>\n"
                + "              <goal>verify</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n"
                + "      <plugin>\n"
                + "        <groupId>org.jacoco</groupId>\n"
                + "        <artifactId>jacoco-maven-plugin</artifactId>\n"
                + "        <version>0.8.11</version>\n"
                + "        <executions>\n"
                + "          <execution>\n"
                + "            <id>prepare-agent-integration</id>\n"
                + "            <goals>\n"
                + "              <goal>prepare-agent-integration</goal>\n"
                + "            </goals>\n"
                + "          </execution>\n"
                + "        </executions>\n"
                + "      </plugin>\n",
            "TestSucceed",
            "ITSucceed");
    Files.write(
        projectDir.resolve("src/test/java/com/example/ITSucceed.java"),
        ("package com.example;\n"
                + "import static org.junit.Assert.assertEquals;\n"
                + "import org.junit.Test;\n"
                + "public class ITSucceed {\n"
                + "  @Test\n"
                + "  public void test_succeed() {\n"
                + "    assertEquals(\"true\", System.getProperty(\"fromArgFile\"));\n"
                + "    assertEquals(\"s3cr3t-credential\", System.getProperty(\"db.password\"));\n"
                + "  }\n"
                + "}\n")
            .getBytes(StandardCharsets.UTF_8));

    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    String previousCoverageArgs = System.getProperty("coverageArgs");
    try {
      String buildOutput =
          runMavenWithJacocoAndTracer(
              pomFile,
              "verify",
              true,
              detectedAgentsByArtifact,
              new HashMap<>(),
              new String[] {
                "-Djacoco.propertyName=coverageArgs", "-DcoverageArgs=@jvm.args -DcliProp=true"
              });

      assertTrue(
          buildOutput.contains("BUILD SUCCESS"),
          "Build must succeed when CLI JaCoCo agent is provided via @jvm.args:\n" + buildOutput);

      List<String> forkingLines = findForkingCommandLines(buildOutput);
      assertEquals(2, forkingLines.size(), "Expected Surefire and Failsafe forks: " + forkingLines);

      String surefireFork = forkingLines.get(0);
      assertTrue(surefireFork.contains("@jvm.args"), "Surefire: " + surefireFork);
      assertEquals(
          0,
          countOccurrences(surefireFork, "-runtime.jar="),
          "Surefire must not inject duplicate JaCoCo when @jvm.args already loads one: "
              + surefireFork);

      String failsafeFork = forkingLines.get(1);
      assertFalse(
          failsafeFork.contains("@jvm.args"),
          "Failsafe must replace @jvm.args containing JaCoCo with a filtered @argfile: "
              + failsafeFork);
      assertFalse(
          failsafeFork.contains("coverage-agent.jar"),
          "JaCoCo from @jvm.args must not leak into Failsafe: " + failsafeFork);
      assertFalse(
          buildOutput.contains("s3cr3t-credential"),
          "Credentials from @jvm.args must never be inlined into Maven debug/fork logs");
      assertFalse(
          failsafeFork.contains("-DfromArgFile=true"),
          "Retained options from @jvm.args must stay inside the filtered @argfile: "
              + failsafeFork);
      assertTrue(
          failsafeFork.contains("dd-jacoco-filtered-"),
          "Failsafe must receive retained options via a filtered @argfile: " + failsafeFork);
      assertTrue(failsafeFork.contains("-DcliProp=true"), "Failsafe: " + failsafeFork);
      assertEquals(2, countOccurrences(failsafeFork, "-javaagent:"), "Failsafe: " + failsafeFork);
      assertTrue(Files.exists(projectDir.resolve("target/jacoco-it.exec")));
    } finally {
      if (previousCoverageArgs == null) {
        System.clearProperty("coverageArgs");
      } else {
        System.setProperty("coverageArgs", previousCoverageArgs);
      }
    }
  }

  private static boolean isJavaVersionAtLeast9() {
    String specVersion = System.getProperty("java.specification.version", "1.8");
    return !specVersion.startsWith("1.");
  }

  private static Path createExecutableJacocoAgentJar(Path jarPath, Path workDir)
      throws IOException {
    return createExecutableAgentJar(jarPath, workDir, "org.jacoco.agent.rt", "TestJacocoPreMain");
  }

  private static Path createExecutableAgentJar(
      Path jarPath, Path workDir, String packageName, String simpleClassName) throws IOException {
    String className = packageName + "." + simpleClassName;
    String relativeClassPath = packageName.replace('.', '/') + "/" + simpleClassName;
    Path sourceFile = workDir.resolve(relativeClassPath + ".java");
    Files.createDirectories(sourceFile.getParent());
    String source =
        "package "
            + packageName
            + ";\n"
            + "import java.lang.instrument.Instrumentation;\n"
            + "public class "
            + simpleClassName
            + " {\n"
            + "  public static void premain(String args, Instrumentation inst) {}\n"
            + "}\n";
    Files.write(sourceFile, source.getBytes(StandardCharsets.UTF_8));
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    assertNotNull(compiler, "JDK JavaCompiler is required to build test agent jar");
    int rc = compiler.run(null, null, null, "-d", workDir.toString(), sourceFile.toString());
    assertEquals(0, rc, "Failed to compile test agent class " + className);

    Path classFile = workDir.resolve(relativeClassPath + ".class");
    Manifest manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    manifest.getMainAttributes().putValue("Premain-Class", className);
    Files.createDirectories(jarPath.getParent());
    try (JarOutputStream jos =
        new JarOutputStream(new FileOutputStream(jarPath.toFile()), manifest)) {
      jos.putNextEntry(new JarEntry(relativeClassPath + ".class"));
      jos.write(Files.readAllBytes(classFile));
      jos.closeEntry();
    }
    return jarPath;
  }

  private static void assumeMavenVersion(ComparableVersion minRequiredMavenVersion) {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire/Failsafe plugin");
  }

  private String runMavenWithJacocoAndTracer(
      File pomFile,
      String goal,
      boolean coverageReportUploadEnabled,
      AtomicReference<JavaAgent> detectedJacocoAgent,
      AtomicReference<String> dedicatedProperty,
      AtomicReference<String> projectArgLineProperty)
      throws Exception {
    Map<String, JavaAgent> detectedAgentsByArtifact = new HashMap<>();
    Map<String, String> capturedProperties = new HashMap<>();
    String output =
        runMavenWithJacocoAndTracer(
            pomFile,
            goal,
            coverageReportUploadEnabled,
            detectedAgentsByArtifact,
            capturedProperties,
            new String[0],
            MavenProjectConfigurator.JACOCO_ARG_LINE_PROPERTY,
            "argLine");
    if (!detectedAgentsByArtifact.isEmpty()) {
      detectedJacocoAgent.set(detectedAgentsByArtifact.values().iterator().next());
    }
    dedicatedProperty.set(
        capturedProperties.get(MavenProjectConfigurator.JACOCO_ARG_LINE_PROPERTY));
    projectArgLineProperty.set(capturedProperties.get("argLine"));
    return output;
  }

  private String runMavenWithJacocoAndTracer(
      File pomFile,
      String goal,
      boolean coverageReportUploadEnabled,
      Map<String, JavaAgent> detectedAgentsByArtifact,
      Map<String, String> capturedProperties,
      String[] additionalCmdLineArgs,
      String... propertyNamesToCapture)
      throws Exception {
    ByteArrayOutputStream stdOutBaos = new ByteArrayOutputStream();
    PrintStream buildOutput = new PrintStream(stdOutBaos);

    ByteArrayOutputStream stdErrBaos = new ByteArrayOutputStream();
    PrintStream buildError = new PrintStream(stdErrBaos);

    Config config = mock(Config.class);
    when(config.isCiVisibilityAutoConfigurationEnabled()).thenReturn(true);
    when(config.getCiVisibilityDebugPort()).thenReturn(null);
    when(config.isCiVisibilityJacocoPluginVersionProvided()).thenReturn(false);
    when(config.getCiVisibilityJacocoPluginVersion())
        .thenReturn(Config.get().getCiVisibilityJacocoPluginVersion());
    when(config.getCiVisibilityAgentJarFile())
        .thenReturn(new File(MavenUtilsTest.class.getResource("simple-agent.jar").toURI()));

    BuildSessionSettings sessionSettings =
        new BuildSessionSettings(
            coverageReportUploadEnabled, Collections.emptyList(), Collections.emptyList());

    AbstractMavenLifecycleParticipant lifecycleParticipant =
        new AbstractMavenLifecycleParticipant() {
          @Override
          public void afterProjectsRead(MavenSession session) {
            for (MavenProject project : session.getProjects()) {
              MavenProjectConfigurator.INSTANCE.configureJacoco(
                  session, project, sessionSettings, config);
            }
          }
        };

    List<String> args = new ArrayList<>();
    args.add("-X");
    args.addAll(Arrays.asList(additionalCmdLineArgs));

    // MavenCli in Maven 3.2.x copies -D properties into JVM System properties, which would leak
    // across tests running in the same worker JVM.
    String previousJacocoPropertyName = System.getProperty("jacoco.propertyName");
    try {
      executeMaven(
          executionEvent -> {
            MojoExecution mojoExecution = executionEvent.getMojoExecution();
            if (!MavenUtils.isTestExecution(mojoExecution)) {
              return false;
            }
            MavenSession session = executionEvent.getSession();
            MavenProject project = executionEvent.getProject();
            for (String propertyName : propertyNamesToCapture) {
              capturedProperties.put(
                  propertyName, project.getProperties().getProperty(propertyName));
            }
            detectedAgentsByArtifact.put(
                mojoExecution.getPlugin().getArtifactId(),
                MavenUtils.getJacocoAgent(session, project, mojoExecution));
            MavenProjectConfigurator.INSTANCE.configureTracer(
                session, project, mojoExecution, Collections.emptyMap(), config);
            return true;
          },
          lifecycleParticipant,
          pomFile,
          goal,
          buildOutput,
          buildError,
          args.toArray(new String[0]));
      return new String(stdOutBaos.toByteArray(), StandardCharsets.UTF_8);
    } catch (Exception | Error e) {
      LOGGER.info("Build output:\n\n{}", stdOutBaos);
      LOGGER.info("Build error:\n\n{}", stdErrBaos);
      throw e;
    } finally {
      if (previousJacocoPropertyName == null) {
        System.clearProperty("jacoco.propertyName");
      } else {
        System.setProperty("jacoco.propertyName", previousJacocoPropertyName);
      }
    }
  }

  private static File createTempProject(
      Path projectDir, String extraPropertiesXml, String pluginsXml, String... testClassNames)
      throws IOException {
    Path testDir = projectDir.resolve("src/test/java/com/example");
    Files.createDirectories(testDir);
    for (String testClassName : testClassNames) {
      String testSource =
          "package com.example;\n"
              + "import static org.junit.Assert.assertTrue;\n"
              + "import org.junit.Test;\n"
              + "public class "
              + testClassName
              + " {\n"
              + "  @Test\n"
              + "  public void test_succeed() {\n"
              + "    assertTrue(true);\n"
              + "  }\n"
              + "}\n";
      Files.write(
          testDir.resolve(testClassName + ".java"), testSource.getBytes(StandardCharsets.UTF_8));
    }

    String pomXml =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n"
            + "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"\n"
            + "         xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"\n"
            + "         xsi:schemaLocation=\"http://maven.apache.org/POM/4.0.0 http://maven.apache.org/maven-v4_0_0.xsd\">\n"
            + "  <modelVersion>4.0.0</modelVersion>\n"
            + "  <groupId>com.datadog.ci.test</groupId>\n"
            + "  <artifactId>maven-jacoco-argline-test</artifactId>\n"
            + "  <version>1.0-SNAPSHOT</version>\n"
            + "  <properties>\n"
            + "    <maven.compiler.source>8</maven.compiler.source>\n"
            + "    <maven.compiler.target>8</maven.compiler.target>\n"
            + "    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>\n"
            + extraPropertiesXml
            + "  </properties>\n"
            + "  <repositories>\n"
            + "    <repository>\n"
            + "      <snapshots><enabled>false</enabled></snapshots>\n"
            + "      <id>central</id>\n"
            + "      <url>https://repo.maven.apache.org/maven2</url>\n"
            + "    </repository>\n"
            + "  </repositories>\n"
            + "  <pluginRepositories>\n"
            + "    <pluginRepository>\n"
            + "      <releases><updatePolicy>never</updatePolicy></releases>\n"
            + "      <snapshots><enabled>false</enabled></snapshots>\n"
            + "      <id>central</id>\n"
            + "      <url>https://repo.maven.apache.org/maven2</url>\n"
            + "    </pluginRepository>\n"
            + "  </pluginRepositories>\n"
            + "  <dependencies>\n"
            + "    <dependency>\n"
            + "      <groupId>junit</groupId>\n"
            + "      <artifactId>junit</artifactId>\n"
            + "      <version>4.13.2</version>\n"
            + "      <scope>test</scope>\n"
            + "    </dependency>\n"
            + "  </dependencies>\n"
            + "  <build>\n"
            + "    <plugins>\n"
            + pluginsXml
            + "    </plugins>\n"
            + "  </build>\n"
            + "</project>\n";
    Path pomPath = projectDir.resolve("pom.xml");
    Files.write(pomPath, pomXml.getBytes(StandardCharsets.UTF_8));
    return pomPath.toFile();
  }

  private static String findForkingCommandLine(String buildOutput) {
    List<String> lines = findForkingCommandLines(buildOutput);
    if (lines.isEmpty()) {
      throw new AssertionError("No 'Forking command line:' found in build output:\n" + buildOutput);
    }
    return lines.get(0);
  }

  private static List<String> findForkingCommandLines(String buildOutput) {
    List<String> lines = new ArrayList<>();
    for (String line : buildOutput.split("\\R")) {
      if (line.contains("Forking command line:")) {
        lines.add(line);
      }
    }
    return lines;
  }

  private static int countOccurrences(String text, String needle) {
    int count = 0;
    int idx = 0;
    while ((idx = text.indexOf(needle, idx)) >= 0) {
      count++;
      idx += needle.length();
    }
    return count;
  }
}
