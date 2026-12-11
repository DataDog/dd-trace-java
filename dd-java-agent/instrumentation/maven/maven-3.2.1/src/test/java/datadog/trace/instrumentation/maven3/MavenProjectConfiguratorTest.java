package datadog.trace.instrumentation.maven3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.api.Config;
import datadog.trace.api.civisibility.domain.BuildSessionSettings;
import datadog.trace.api.civisibility.domain.JavaAgent;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MavenProjectConfiguratorTest extends AbstractMavenTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(MavenProjectConfiguratorTest.class);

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

  @Test
  public void testTracerAddedJacocoInjectedIntoExplicitSurefireArgLineWithoutArgLineReference(
      @TempDir Path projectDir) throws Exception {
    File pomFile =
        createTempProject(
            projectDir,
            "    <argLine>-DprojectArgLineProp=shouldNotBePulledIn</argLine>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>3.0.0</version>\n"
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

  @Test
  public void testTracerAddedJacocoInjectedIntoExplicitFailsafeArgLineWithoutArgLineReference(
      @TempDir Path projectDir) throws Exception {
    File pomFile =
        createTempProject(
            projectDir,
            "    <argLine>-DprojectArgLineProp=shouldNotBePulledIn</argLine>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-failsafe-plugin</artifactId>\n"
                + "        <version>3.0.0</version>\n"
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
  @ValueSource(strings = {"@{argLine} -DexplicitProp=true", "${argLine} -DexplicitProp=true"})
  public void testArgLineReferencingArgLinePropertyDoesNotDuplicateJacoco(
      String surefireArgLine, @TempDir Path projectDir) throws Exception {
    File pomFile =
        createTempProject(
            projectDir,
            "    <argLine>-DprojectArgLineProp=true</argLine>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>3.0.0</version>\n"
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

  @Test
  public void testProjectConfiguredJacocoIsUnchanged(@TempDir Path projectDir) throws Exception {
    File pomFile =
        createTempProject(
            projectDir,
            "    <argLine>-DprojectArgLineProp=true</argLine>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>3.0.0</version>\n"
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

  @Test
  public void testCoverageReportUploadOffDoesNotAddJacoco(@TempDir Path projectDir)
      throws Exception {
    File pomFile =
        createTempProject(
            projectDir,
            "    <argLine>-DprojectArgLineProp=shouldNotBePulledIn</argLine>\n",
            "      <plugin>\n"
                + "        <groupId>org.apache.maven.plugins</groupId>\n"
                + "        <artifactId>maven-surefire-plugin</artifactId>\n"
                + "        <version>3.0.0</version>\n"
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

  private String runMavenWithJacocoAndTracer(
      File pomFile,
      String goal,
      boolean coverageReportUploadEnabled,
      AtomicReference<JavaAgent> detectedJacocoAgent,
      AtomicReference<String> dedicatedProperty,
      AtomicReference<String> projectArgLineProperty)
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

    try {
      executeMaven(
          executionEvent -> {
            MojoExecution mojoExecution = executionEvent.getMojoExecution();
            if (!MavenUtils.isTestExecution(mojoExecution)) {
              return false;
            }
            MavenSession session = executionEvent.getSession();
            MavenProject project = executionEvent.getProject();
            dedicatedProperty.set(
                project
                    .getProperties()
                    .getProperty(MavenProjectConfigurator.JACOCO_ARG_LINE_PROPERTY));
            projectArgLineProperty.set(project.getProperties().getProperty("argLine"));
            detectedJacocoAgent.set(MavenUtils.getJacocoAgent(session, project, mojoExecution));
            MavenProjectConfigurator.INSTANCE.configureTracer(
                session, project, mojoExecution, Collections.emptyMap(), config);
            return true;
          },
          lifecycleParticipant,
          pomFile,
          goal,
          buildOutput,
          buildError,
          "-X");
      return new String(stdOutBaos.toByteArray(), StandardCharsets.UTF_8);
    } catch (Exception | Error e) {
      LOGGER.info("Build output:\n\n{}", stdOutBaos);
      LOGGER.info("Build error:\n\n{}", stdErrBaos);
      throw e;
    }
  }

  private static File createTempProject(
      Path projectDir, String extraPropertiesXml, String pluginsXml, String testClassName)
      throws IOException {
    Path testDir = projectDir.resolve("src/test/java/com/example");
    Files.createDirectories(testDir);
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
    for (String line : buildOutput.split("\\R")) {
      if (line.contains("Forking command line:")) {
        return line;
      }
    }
    throw new AssertionError("No 'Forking command line:' found in build output:\n" + buildOutput);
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
