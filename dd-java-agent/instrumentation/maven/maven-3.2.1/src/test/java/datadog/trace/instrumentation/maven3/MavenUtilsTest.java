package datadog.trace.instrumentation.maven3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import datadog.trace.api.civisibility.domain.JavaAgent;
import freemarker.template.Configuration;
import freemarker.template.Template;
import freemarker.template.TemplateException;
import freemarker.template.TemplateExceptionHandler;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.PlexusContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

public class MavenUtilsTest extends AbstractMavenTest {

  private static final Configuration FREEMARKER = new Configuration(Configuration.VERSION_2_3_30);

  static {
    FREEMARKER.setClassForTemplateLoading(MavenUtilsTest.class, "");
    FREEMARKER.setDefaultEncoding("UTF-8");
    FREEMARKER.setTemplateExceptionHandler(TemplateExceptionHandler.RETHROW_HANDLER);
    FREEMARKER.setLogTemplateExceptions(true);
    FREEMARKER.setWrapUncheckedExceptions(true);
  }

  private static final ComparableVersion SUREFIRE_3_0_0 = new ComparableVersion("3.0.0");
  private static final ComparableVersion SUREFIRE_3_2_0 = new ComparableVersion("3.2.0");
  private static final ComparableVersion MAVEN_3_3_1 = new ComparableVersion("3.3.1");

  public static Stream<Arguments> surefireVersions() {
    return Stream.of(
        Arguments.of(new ComparableVersion("2.17"), new ComparableVersion("3.0.0")),
        Arguments.of(new ComparableVersion("2.21.0"), new ComparableVersion("3.0.0")),
        Arguments.of(new ComparableVersion("3.0.0"), new ComparableVersion("3.0.0")),
        Arguments.of(new ComparableVersion("3.5.0"), new ComparableVersion("3.6.3")),
        Arguments.of(
            new ComparableVersion(getLatestMavenSurefireVersion()),
            new ComparableVersion("3.6.3")));
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetMojoConfigValueReturnsNullIfValueNotSet(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    executeMaven(
        this::assertGetMojoConfigValueReturnsNullIfValueNotSet,
        "samplePom.xml",
        String.format(
            "org.apache.maven.plugins:maven-surefire-plugin:%s:test", surefirePluginVersion));
  }

  private boolean assertGetMojoConfigValueReturnsNullIfValueNotSet(ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }
    MavenSession session = executionEvent.getSession();
    String forkCount = MavenUtils.getConfigurationValue(session, mojoExecution, "forkCount");
    assertNull(forkCount);
    return true;
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetMojoConfigValueReturnsConfiguredValue(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    executeMaven(
        this::assertGetMojoConfigValueReturnsConfiguredValue,
        "samplePom.xml",
        String.format(
            "org.apache.maven.plugins:maven-surefire-plugin:%s:test", surefirePluginVersion));
  }

  private boolean assertGetMojoConfigValueReturnsConfiguredValue(ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }
    MavenSession session = executionEvent.getSession();
    String threadCount = MavenUtils.getConfigurationValue(session, mojoExecution, "threadCount");
    assertEquals("112", threadCount);
    return true;
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetMojoConfigValueResolvesPropertyPlaceholders(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    executeMaven(
        this::assertGetMojoConfigValueResolvesPropertyPlaceholders,
        "samplePom.xml",
        String.format(
            "org.apache.maven.plugins:maven-surefire-plugin:%s:test", surefirePluginVersion));
  }

  private boolean assertGetMojoConfigValueResolvesPropertyPlaceholders(
      ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }
    MavenSession session = executionEvent.getSession();
    String forkedProcessExitTimeoutInSeconds =
        MavenUtils.getConfigurationValue(session, mojoExecution, "forkedProcessTimeoutInSeconds");
    assertEquals("887", forkedProcessExitTimeoutInSeconds);
    return true;
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetMojoConfigValueResolvesPropertiesSuppliedViaCmdLine(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    executeMaven(
        this::assertGetMojoConfigValueResolvesPropertiesSuppliedViaCmdLine,
        "samplePom.xml",
        String.format(
            "org.apache.maven.plugins:maven-surefire-plugin:%s:test", surefirePluginVersion),
        "-Dsurefire.parallel.timeout=112233");
  }

  private boolean assertGetMojoConfigValueResolvesPropertiesSuppliedViaCmdLine(
      ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }
    MavenSession session = executionEvent.getSession();
    String parallelTestsTimeoutInSeconds =
        MavenUtils.getConfigurationValue(session, mojoExecution, "parallelTestsTimeoutInSeconds");
    assertEquals("112233", parallelTestsTimeoutInSeconds);
    return true;
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetArgLineResolvesLatePropertyPlaceholders(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    executeMaven(
        this::assertGetArgLineResolvesLatePropertyPlaceholders,
        "samplePom.xml",
        String.format(
            "org.apache.maven.plugins:maven-surefire-plugin:%s:test", surefirePluginVersion));
  }

  private boolean assertGetArgLineResolvesLatePropertyPlaceholders(ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }
    MavenSession session = executionEvent.getSession();
    MavenProject project = executionEvent.getProject();
    String argLine = MavenUtils.getArgLine(session, project, mojoExecution);
    assertEquals("-Xms128m -Xmx2g", argLine);
    return true;
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetJacocoAgent(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    executeMaven(this::assertGetJacocoAgent, "samplePomJacoco.xml", "test");
  }

  private boolean assertGetJacocoAgent(ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }
    MavenSession session = executionEvent.getSession();
    MavenProject project = executionEvent.getProject();
    JavaAgent jacocoAgent = MavenUtils.getJacocoAgent(session, project, mojoExecution);
    assertNotNull(jacocoAgent);
    assertTrue(jacocoAgent.getPath().endsWith("org.jacoco.agent-0.8.11-runtime.jar"));
    assertNotNull(jacocoAgent.getArguments());
    return true;
  }

  @Test
  public void testGetJacocoAgentFallsBackToDedicatedJacocoProperty() throws Exception {
    executeMaven(
        executionEvent -> {
          MojoExecution mojoExecution = executionEvent.getMojoExecution();
          if (!MavenUtils.isTestExecution(mojoExecution)) {
            return false;
          }
          MavenSession session = executionEvent.getSession();
          MavenProject project = executionEvent.getProject();

          assertNull(MavenUtils.getJacocoAgent(session, project, mojoExecution));

          // A non-JaCoCo -javaagent without '=' must not mask the dedicated JaCoCo property
          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  "-javaagent:/tmp/other-agent.jar -Dfoo=bar",
                  mojoExecution.getConfiguration(),
                  "argLine"));
          project
              .getProperties()
              .setProperty(
                  MavenProjectConfigurator.JACOCO_ARG_LINE_PROPERTY,
                  "-javaagent:/tmp/org.jacoco.agent-0.8.16-runtime.jar=destfile=/tmp/jacoco.exec");

          JavaAgent jacocoAgent = MavenUtils.getJacocoAgent(session, project, mojoExecution);
          assertNotNull(jacocoAgent);
          assertEquals("/tmp/org.jacoco.agent-0.8.16-runtime.jar", jacocoAgent.getPath());
          assertEquals("destfile=/tmp/jacoco.exec", jacocoAgent.getArguments());
          return true;
        },
        "sampleProjectSurefireArgLine/pom.xml",
        "test");
  }

  @Test
  public void testParseAndExtractJacocoAgentHandlesQuotesWhitespaceAndOtherAgents() {
    assertNull(MavenUtils.parseJacocoAgent("-javaagent:/tmp/other-agent.jar -Dfoo=bar"));
    assertNull(MavenUtils.parseJacocoAgent("-javaagent:/tmp/other-agent.jar=opt=jacoco"));
    assertNull(
        MavenUtils.parseJacocoAgent("-javaagent:/work/jacoco-demo/tools/other-agent.jar -Dfoo=1"));
    assertNull(
        MavenUtils.parseJacocoAgent("-javaagent:/work/jacoco-demo/tools/other-agent.jar=opt=1"));

    JavaAgent optionless =
        MavenUtils.parseJacocoAgent("-Dfoo=bar\n\t-javaagent:/tmp/org.jacoco.agent-runtime.jar");
    assertNotNull(optionless);
    assertEquals("/tmp/org.jacoco.agent-runtime.jar", optionless.getPath());
    assertNull(optionless.getArguments());

    String quotedArgLine =
        "\"-javaagent:/my path/org.jacoco.agent-0.8.16-runtime.jar=destfile=/my path/jacoco.exec\" -Dother=1";
    assertEquals(
        "\"-javaagent:/my path/org.jacoco.agent-0.8.16-runtime.jar=destfile=/my path/jacoco.exec\"",
        MavenUtils.extractJacocoAgentArg(quotedArgLine));
    JavaAgent quoted = MavenUtils.parseJacocoAgent(quotedArgLine);
    assertNotNull(quoted);
    assertEquals("/my path/org.jacoco.agent-0.8.16-runtime.jar", quoted.getPath());
    assertEquals("destfile=/my path/jacoco.exec", quoted.getArguments());
  }

  @Test
  public void testParseJacocoAgentVerifiesExistingJarManifest(@TempDir Path tempDir)
      throws Exception {
    Path jacocoDir = tempDir.resolve("jacoco-demo/tools");
    Files.createDirectories(jacocoDir);

    Path unrelatedNamedJacoco =
        createAgentJar(jacocoDir.resolve("jacoco-helper.jar"), "com.example.HelperAgent");
    assertNull(
        MavenUtils.parseJacocoAgent("-javaagent:" + unrelatedNamedJacoco.toAbsolutePath()),
        "Non-JaCoCo JAR on disk must not match even if its filename contains jacoco");

    Path unrelatedInJacocoDir =
        createAgentJar(jacocoDir.resolve("other-agent.jar"), "com.example.OtherAgent");
    assertNull(
        MavenUtils.parseJacocoAgent("-javaagent:" + unrelatedInJacocoDir.toAbsolutePath()),
        "Unrelated JAR in a jacoco* directory must not match");

    Path renamedJacoco =
        createAgentJar(
            tempDir.resolve("custom-coverage.jar"), "org.jacoco.agent.rt.internal_c6d9594.PreMain");
    JavaAgent detectedAbsolute =
        MavenUtils.parseJacocoAgent("-javaagent:" + renamedJacoco.toAbsolutePath());
    assertNotNull(detectedAbsolute, "Renamed JaCoCo JAR on disk should be detected via manifest");
    assertEquals(renamedJacoco.toAbsolutePath().toString(), detectedAbsolute.getPath());
    assertNull(detectedAbsolute.getArguments());

    JavaAgent detectedRelative =
        MavenUtils.parseJacocoAgent(
            "-javaagent:custom-coverage.jar=destfile=jacoco.exec", tempDir.toFile());
    assertNotNull(detectedRelative, "Relative renamed JaCoCo JAR should be resolved via baseDir");
    assertEquals("custom-coverage.jar", detectedRelative.getPath());
    assertEquals("destfile=jacoco.exec", detectedRelative.getArguments());
  }

  @Test
  public void testGetJacocoAgentResolvesRelativePathFromCustomWorkingDirectory(
      @TempDir Path tempDir) throws Exception {
    Path forkDir = tempDir.resolve("custom-fork-dir");
    Files.createDirectories(forkDir.resolve("jacoco"));
    createAgentJar(
        forkDir.resolve("jacoco/coverage-agent.jar"),
        "org.jacoco.agent.rt.internal_c6d9594.PreMain");
    createAgentJar(forkDir.resolve("jacoco-fake.jar"), "com.example.NotJacoco");
    Path numberedFork1Dir = tempDir.resolve("numbered-fork-1");
    Files.createDirectories(numberedFork1Dir);
    createAgentJar(numberedFork1Dir.resolve("coverage-agent.jar"), "com.example.ForkOneOther");
    Path numberedFork2Dir = tempDir.resolve("numbered-fork-2");
    Files.createDirectories(numberedFork2Dir);
    createAgentJar(
        numberedFork2Dir.resolve("coverage-agent.jar"),
        "org.jacoco.agent.rt.internal_c6d9594.PreMain");
    createAgentJar(numberedFork2Dir.resolve("jacoco-fake.jar"), "com.example.NotJacoco");
    Path parallelFork2Dir = tempDir.resolve("parallel-fork-2");
    Files.createDirectories(parallelFork2Dir);
    createAgentJar(
        parallelFork2Dir.resolve("coverage-agent.jar"),
        "org.jacoco.agent.rt.internal_c6d9594.PreMain");
    Path sharedParentAgentsDir = tempDir.resolve("shared-agents");
    Files.createDirectories(sharedParentAgentsDir);
    createAgentJar(
        sharedParentAgentsDir.resolve("coverage-agent.jar"),
        "org.jacoco.agent.rt.internal_c6d9594.PreMain");

    executeMaven(
        executionEvent -> {
          MojoExecution mojoExecution = executionEvent.getMojoExecution();
          if (!MavenUtils.isTestExecution(mojoExecution)) {
            return false;
          }
          MavenSession session = executionEvent.getSession();
          MavenProject project = executionEvent.getProject();

          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  forkDir.toAbsolutePath().toString(),
                  mojoExecution.getConfiguration(),
                  "workingDirectory"));

          assertEquals(
              forkDir.toFile(), MavenUtils.getWorkingDirectory(session, project, mojoExecution));

          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  "-javaagent:jacoco/coverage-agent.jar=destfile=it.exec -Dfoo=bar",
                  mojoExecution.getConfiguration(),
                  "argLine"));
          JavaAgent detected = MavenUtils.getJacocoAgent(session, project, mojoExecution);
          assertNotNull(
              detected,
              "Relative renamed JaCoCo agent in custom workingDirectory must be detected");
          assertEquals("jacoco/coverage-agent.jar", detected.getPath());
          assertEquals("destfile=it.exec", detected.getArguments());

          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  "-javaagent:jacoco-fake.jar -Dfoo=bar",
                  mojoExecution.getConfiguration(),
                  "argLine"));
          assertNull(
              MavenUtils.getJacocoAgent(session, project, mojoExecution),
              "Non-JaCoCo JAR in custom workingDirectory must be rejected by manifest check");

          // Serial build with default forkCount=1: stale JaCoCo in fork-2 must be ignored when
          // active fork-1 loads an unrelated agent
          String forkTemplateDir =
              tempDir.toAbsolutePath() + "/numbered-fork-${surefire.forkNumber}";
          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  forkTemplateDir, mojoExecution.getConfiguration(), "workingDirectory"));
          assertEquals(
              new File(forkTemplateDir),
              MavenUtils.getWorkingDirectory(session, project, mojoExecution));
          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  "-javaagent:coverage-agent.jar=destfile=fork.exec -Dfoo=bar",
                  mojoExecution.getConfiguration(),
                  "argLine"));
          assertNull(
              MavenUtils.getJacocoAgent(session, project, mojoExecution),
              "Stale JaCoCo JAR in inactive fork-2 must not suppress coverage in a serial forkCount=1 build");

          // With forkCount=2, fork-2 is an active fork and its renamed JaCoCo agent must be
          // detected
          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  "2", mojoExecution.getConfiguration(), "forkCount"));
          JavaAgent detectedInForkDir = MavenUtils.getJacocoAgent(session, project, mojoExecution);
          assertNotNull(
              detectedInForkDir,
              "Relative renamed JaCoCo agent in active fork-2 directory must be detected when forkCount=2");
          assertEquals("coverage-agent.jar", detectedInForkDir.getPath());
          assertEquals("destfile=fork.exec", detectedInForkDir.getArguments());

          // Legacy Surefire forkMode=perthread overrides forkCount=1 (uses threadCount) in both
          // fork-bound lookup paths, so fork-2 must still be scanned.
          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  "1", mojoExecution.getConfiguration(), "forkCount"));
          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  "perthread", mojoExecution.getConfiguration(), "forkMode"));
          assertNull(
              MavenUtils.getMaxActiveForkNumber(session, mojoExecution),
              "Legacy forkMode=perthread must leave fork scanning unbounded even with forkCount=1");
          assertNull(
              MavenUtils.resolveConfiguredMaxActiveFork(session, mojoExecution, "1", "perthread"),
              "Configured forkMode=perthread must take precedence over forkCount=1");
          JavaAgent detectedInPerThreadFork =
              MavenUtils.getJacocoAgent(session, project, mojoExecution);
          assertNotNull(
              detectedInPerThreadFork,
              "Legacy forkMode=perthread must scan fork-2 even when forkCount=1");
          assertEquals("coverage-agent.jar", detectedInPerThreadFork.getPath());
          assertEquals("destfile=fork.exec", detectedInPerThreadFork.getArguments());
          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  "once", mojoExecution.getConfiguration(), "forkMode"));
          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  "2", mojoExecution.getConfiguration(), "forkCount"));

          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  "-javaagent:jacoco-fake.jar -Dfoo=bar",
                  mojoExecution.getConfiguration(),
                  "argLine"));
          assertNull(
              MavenUtils.getJacocoAgent(session, project, mojoExecution),
              "Non-JaCoCo JAR in numbered fork-2 directory must be rejected by manifest check");

          // Parallel reactor build (-T 2) with forkCount=1: fork-2 may be drawn even when fork-1
          // is absent
          int previousConcurrency = session.getRequest().getDegreeOfConcurrency();
          try {
            session.getRequest().setDegreeOfConcurrency(2);
            mojoExecution.setConfiguration(
                MavenUtils.setXmlConfigurationValue(
                    "1", mojoExecution.getConfiguration(), "forkCount"));
            mojoExecution.setConfiguration(
                MavenUtils.setXmlConfigurationValue(
                    tempDir.toAbsolutePath() + "/parallel-fork-${surefire.forkNumber}",
                    mojoExecution.getConfiguration(),
                    "workingDirectory"));
            mojoExecution.setConfiguration(
                MavenUtils.setXmlConfigurationValue(
                    "-javaagent:coverage-agent.jar=destfile=parallel.exec -Dfoo=bar",
                    mojoExecution.getConfiguration(),
                    "argLine"));
            JavaAgent detectedInParallelFork =
                MavenUtils.getJacocoAgent(session, project, mojoExecution);
            assertNotNull(
                detectedInParallelFork,
                "In parallel builds (-T 2), fork-2 must be detected even with forkCount=1");
            assertEquals("coverage-agent.jar", detectedInParallelFork.getPath());
            assertEquals("destfile=parallel.exec", detectedInParallelFork.getArguments());
          } finally {
            session.getRequest().setDegreeOfConcurrency(previousConcurrency);
          }

          // Uncreated numbered fork directory with relative ../ path into parent
          String uncreatedForkDir =
              tempDir.toAbsolutePath() + "/uncreated-fork-${surefire.forkNumber}";
          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  uncreatedForkDir, mojoExecution.getConfiguration(), "workingDirectory"));
          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  "-javaagent:../shared-agents/coverage-agent.jar=destfile=parent.exec",
                  mojoExecution.getConfiguration(),
                  "argLine"));
          JavaAgent detectedViaParent = MavenUtils.getJacocoAgent(session, project, mojoExecution);
          assertNotNull(
              detectedViaParent,
              "Relative agent climbing out of uncreated fork directory must be detected");
          assertEquals("../shared-agents/coverage-agent.jar", detectedViaParent.getPath());
          assertEquals("destfile=parent.exec", detectedViaParent.getArguments());

          // Unnormalized relative workingDirectory (unused/.. where unused does not exist)
          Path normalizedTargetDir = project.getBasedir().toPath();
          mojoExecution.setConfiguration(
              MavenUtils.setXmlConfigurationValue(
                  "unused/..", mojoExecution.getConfiguration(), "workingDirectory"));
          assertEquals(
              normalizedTargetDir.toFile(),
              MavenUtils.getWorkingDirectory(session, project, mojoExecution));
          return true;
        },
        "sampleProjectSurefireArgLine/pom.xml",
        "test");
  }

  @Test
  public void testParseJacocoAgentPreservesSymlinkResolution(@TempDir Path tempDir)
      throws Exception {
    Path realRoot = tempDir.resolve("real");
    Path realSub = realRoot.resolve("sub");
    Files.createDirectories(realSub);

    // Real target via symlink/.. is a renamed JaCoCo agent, whereas lexical collapse hits a
    // non-JaCoCo jar directly under tempDir.
    createAgentJar(
        realRoot.resolve("coverage-agent.jar"), "org.jacoco.agent.rt.internal_c6d9594.PreMain");
    createAgentJar(tempDir.resolve("coverage-agent.jar"), "com.example.LexicalDecoy");

    // Inverse: real target via symlink/.. is non-JaCoCo, whereas lexical collapse hits JaCoCo.
    createAgentJar(realRoot.resolve("other-agent.jar"), "com.example.NotJacoco");
    createAgentJar(
        tempDir.resolve("other-agent.jar"), "org.jacoco.agent.rt.internal_c6d9594.PreMain");

    Path symlink = tempDir.resolve("link");
    try {
      Files.createSymbolicLink(symlink, realSub);
    } catch (UnsupportedOperationException | IOException e) {
      assumeTrue(false, "Filesystem does not support symlinks: " + e.getMessage());
    }

    JavaAgent detectedThroughSymlink =
        MavenUtils.parseJacocoAgent(
            "-javaagent:link/../coverage-agent.jar=destfile=sym.exec", tempDir.toFile());
    assertNotNull(
        detectedThroughSymlink,
        "Symlink traversal must inspect real/coverage-agent.jar rather than collapsing link/..");
    assertEquals("link/../coverage-agent.jar", detectedThroughSymlink.getPath());
    assertEquals("destfile=sym.exec", detectedThroughSymlink.getArguments());

    assertNull(
        MavenUtils.parseJacocoAgent("-javaagent:link/../other-agent.jar", tempDir.toFile()),
        "Symlink traversal must inspect non-JaCoCo real/other-agent.jar rather than collapsing link/..");
  }

  @Test
  public void testRemoveJacocoAgentArgsPreservesOrdinaryFlags(@TempDir Path tempDir)
      throws Exception {
    Path renamedJacoco =
        createAgentJar(
            tempDir.resolve("custom-cov.jar"), "org.jacoco.agent.rt.internal_c6d9594.PreMain");
    Path otherAgent = createAgentJar(tempDir.resolve("other-agent.jar"), "com.example.OtherAgent");

    String cliValue =
        "-javaagent:"
            + renamedJacoco.toAbsolutePath()
            + "=destfile=cli.exec --add-opens java.base/java.lang=ALL-UNNAMED -Dmsg=\"hello world\" -javaagent:"
            + otherAgent.toAbsolutePath();
    assertEquals(
        "--add-opens java.base/java.lang=ALL-UNNAMED -Dmsg=\"hello world\" -javaagent:"
            + otherAgent.toAbsolutePath(),
        MavenUtils.removeJacocoAgentArgs(cliValue, tempDir.toFile()));
  }

  @Test
  public void testQuotedAndJvmArgFileJacocoAgentDetectionAndFiltering(@TempDir Path tempDir)
      throws Exception {
    Path spacedDir = tempDir.resolve("path with spaces");
    Files.createDirectories(spacedDir);
    Path renamedJacocoInSpacedDir =
        createAgentJar(
            spacedDir.resolve("coverage-agent.jar"),
            "org.jacoco.agent.rt.internal_c6d9594.PreMain");

    // Partially quoted -javaagent:"/path with spaces/coverage-agent.jar=destfile=cli.exec"
    String partiallyQuoted =
        "-javaagent:\""
            + renamedJacocoInSpacedDir.toAbsolutePath()
            + "=destfile=cli.exec\" -Dkeep=1";
    JavaAgent parsedPartiallyQuoted =
        MavenUtils.parseJacocoAgent(partiallyQuoted, tempDir.toFile());
    assertNotNull(parsedPartiallyQuoted, "Partially quoted renamed JaCoCo agent must be detected");
    assertEquals(
        renamedJacocoInSpacedDir.toAbsolutePath().toString(), parsedPartiallyQuoted.getPath());
    assertEquals("destfile=cli.exec", parsedPartiallyQuoted.getArguments());
    assertEquals("-Dkeep=1", MavenUtils.removeJacocoAgentArgs(partiallyQuoted, tempDir.toFile()));

    // Split-quoted -javaagent:"/path with spaces/coverage-agent.jar"=destfile=cli.exec
    String splitQuoted =
        "-javaagent:\""
            + renamedJacocoInSpacedDir.toAbsolutePath()
            + "\"=destfile=cli.exec -Dkeep=2";
    assertNotNull(MavenUtils.parseJacocoAgent(splitQuoted, tempDir.toFile()));
    assertEquals("-Dkeep=2", MavenUtils.removeJacocoAgentArgs(splitQuoted, tempDir.toFile()));

    // JVM argument file containing a JaCoCo agent alongside ordinary JVM options, credentials,
    // and comments: filtering must keep retained options in a filtered @argfile (never inline them)
    Path argFileWithJacoco = tempDir.resolve("jvm.args");
    Files.write(
        argFileWithJacoco,
        ("# comment\n"
                + "--add-opens java.base/java.lang=ALL-UNNAMED\n"
                + "-javaagent:\""
                + renamedJacocoInSpacedDir.toAbsolutePath()
                + "=destfile=argfile.exec\"\n"
                + "-Dmsg=\"hello world\"\n"
                + "-Dquoted=\"say \\\"hi\\\"\"\n"
                + "-Ddb.password=s3cr3t-credential\n")
            .getBytes(StandardCharsets.UTF_8));
    JavaAgent parsedFromArgFile =
        MavenUtils.parseJacocoAgent("@jvm.args -Dextra=1", tempDir.toFile());
    assertNotNull(parsedFromArgFile, "JaCoCo agent inside @jvm.args must be detected");
    assertEquals(renamedJacocoInSpacedDir.toAbsolutePath().toString(), parsedFromArgFile.getPath());
    assertEquals("destfile=argfile.exec", parsedFromArgFile.getArguments());
    String filteredArgLine =
        MavenUtils.removeJacocoAgentArgs("@jvm.args -Dextra=1", tempDir.toFile());
    assertFalse(
        filteredArgLine.contains("s3cr3t-credential"),
        "Filtered argLine must keep credentials out of the command line: " + filteredArgLine);
    assertFalse(
        filteredArgLine.contains("coverage-agent.jar"),
        "Filtered argLine must omit the JaCoCo agent: " + filteredArgLine);
    assertTrue(
        filteredArgLine.startsWith("@") && filteredArgLine.endsWith(" -Dextra=1"),
        "Filtered argLine must reference a filtered @argfile plus trailing flags: "
            + filteredArgLine);
    Path filteredFilePath =
        extractArgFilePath(
            filteredArgLine.substring(0, filteredArgLine.length() - " -Dextra=1".length()));
    assertTrue(Files.isRegularFile(filteredFilePath), "Filtered @argfile must exist on disk");
    assertEquals(
        Arrays.asList(
            "--add-opens",
            "java.base/java.lang=ALL-UNNAMED",
            "-Dmsg=hello world",
            "-Dquoted=say \"hi\"",
            "-Ddb.password=s3cr3t-credential"),
        MavenUtils.parseJvmArgFile(filteredFilePath.toFile()));

    // JVM argument file containing only JaCoCo is dropped without leaving a filtered @argfile
    Path jacocoOnlyArgFile = tempDir.resolve("jacoco-only.args");
    Files.write(
        jacocoOnlyArgFile,
        ("-javaagent:\"" + renamedJacocoInSpacedDir.toAbsolutePath() + "\"\n")
            .getBytes(StandardCharsets.UTF_8));
    assertEquals(
        "-Dextra=2",
        MavenUtils.removeJacocoAgentArgs("@jacoco-only.args -Dextra=2", tempDir.toFile()));

    // OpenJDK launcher comment rule: inline '#' discards the unfinished unquoted token before it
    Path inlineCommentArgFile = spacedDir.resolve("inline-comment.args");
    Files.write(
        inlineCommentArgFile,
        ("-javaagent:coverage-agent.jar#disabled\n-DkeptAfterComment=1\n")
            .getBytes(StandardCharsets.UTF_8));
    assertEquals(
        Collections.singletonList("-DkeptAfterComment=1"),
        MavenUtils.parseJvmArgFile(inlineCommentArgFile.toFile()));
    assertNull(
        MavenUtils.parseJacocoAgent("@inline-comment.args", spacedDir.toFile()),
        "Unfinished -javaagent token before inline '#' must be discarded per OpenJDK args.c");
    assertEquals(
        "@inline-comment.args",
        MavenUtils.removeJacocoAgentArgs("@inline-comment.args", spacedDir.toFile()));

    // Space before '#' terminates the option token
    Path spacedCommentArgFile = spacedDir.resolve("spaced-comment.args");
    Files.write(
        spacedCommentArgFile,
        ("-javaagent:coverage-agent.jar # trailing comment\n").getBytes(StandardCharsets.UTF_8));
    assertNotNull(
        MavenUtils.parseJacocoAgent("@spaced-comment.args", spacedDir.toFile()),
        "Whitespace before '#' terminates the option token");

    // JVM argument file without JaCoCo stays intact, and @@escaped is not treated as an argfile
    Path plainArgFile = tempDir.resolve("plain.args");
    Files.write(plainArgFile, "-Xmx512m\n".getBytes(StandardCharsets.UTF_8));
    assertNull(MavenUtils.parseJacocoAgent("@plain.args @@jvm.args", tempDir.toFile()));
    assertEquals(
        "@plain.args @@jvm.args",
        MavenUtils.removeJacocoAgentArgs("@plain.args @@jvm.args", tempDir.toFile()));

    // Multi-context lookup: relative agent & argfile live in Surefire dir, absent from Failsafe dir
    Path surefireDir = tempDir.resolve("surefire-dir");
    Path failsafeDir = tempDir.resolve("failsafe-dir");
    Files.createDirectories(surefireDir.resolve("tools"));
    Files.createDirectories(failsafeDir);
    createAgentJar(
        surefireDir.resolve("tools/coverage-agent.jar"),
        "org.jacoco.agent.rt.internal_c6d9594.PreMain");
    Files.write(
        surefireDir.resolve("sf.args"),
        "-javaagent:tools/coverage-agent.jar=destfile=sf.exec\n-DfromSfFile=true\n"
            .getBytes(StandardCharsets.UTF_8));
    List<MavenUtils.AgentLookupContext> multiContexts =
        Arrays.asList(
            new MavenUtils.AgentLookupContext(failsafeDir.toFile(), 1),
            new MavenUtils.AgentLookupContext(surefireDir.toFile(), 1));
    assertEquals(
        "-DcliFlag=true",
        MavenUtils.removeJacocoAgentArgs(
            "-javaagent:tools/coverage-agent.jar=destfile=cli.exec -DcliFlag=true", multiContexts));
    String filteredMultiArgLine =
        MavenUtils.removeJacocoAgentArgs("@sf.args -DcliFlag=true", multiContexts);
    assertTrue(
        filteredMultiArgLine.startsWith("@") && filteredMultiArgLine.endsWith(" -DcliFlag=true"),
        "Filtered multi-context argLine must reference a filtered @argfile: "
            + filteredMultiArgLine);
    Path filteredMultiFile =
        extractArgFilePath(
            filteredMultiArgLine.substring(
                0, filteredMultiArgLine.length() - " -DcliFlag=true".length()));
    assertEquals(
        Collections.singletonList("-DfromSfFile=true"),
        MavenUtils.parseJvmArgFile(filteredMultiFile.toFile()));
  }

  private static Path extractArgFilePath(String argFileToken) {
    String unquoted =
        argFileToken.length() >= 2
                && ((argFileToken.startsWith("\"") && argFileToken.endsWith("\""))
                    || (argFileToken.startsWith("'") && argFileToken.endsWith("'")))
            ? argFileToken.substring(1, argFileToken.length() - 1)
            : argFileToken;
    assertTrue(unquoted.startsWith("@"), "Expected @argfile token: " + argFileToken);
    return new File(unquoted.substring(1)).toPath();
  }

  private static Path createAgentJar(Path jarPath, String premainClass) throws IOException {
    Manifest manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    manifest.getMainAttributes().putValue("Premain-Class", premainClass);
    try (JarOutputStream jos =
        new JarOutputStream(new FileOutputStream(jarPath.toFile()), manifest)) {
      jos.flush();
    }
    return jarPath;
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetEffectiveJvmFallbackUsesJvmProperty(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    executeMaven(
        this::assertGetEffectiveJvmFallbackUsesJvmProperty,
        "samplePom.xml",
        String.format(
            "org.apache.maven.plugins:maven-surefire-plugin:%s:test", surefirePluginVersion));
  }

  private boolean assertGetEffectiveJvmFallbackUsesJvmProperty(ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }
    MavenSession session = executionEvent.getSession();
    String effectiveJvm = MavenUtils.getEffectiveJvmFallback(session, mojoExecution);
    assertEquals("jvm-config-property-value", effectiveJvm);
    return true;
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetEffectiveJvmFallbackUsesToolchains(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    assumeTrue(surefirePluginVersion.compareTo(SUREFIRE_3_0_0) >= 0);
    assumeTrue(getCurrentMavenVersion().compareTo(MAVEN_3_3_1) >= 0);

    File toolchainsFile = createToolchainsFile();
    executeMaven(
        this::assertGetEffectiveJvmFallbackUsesToolchains,
        "samplePomToolchains.xml",
        String.format(
            "org.apache.maven.plugins:maven-surefire-plugin:%s:test", surefirePluginVersion),
        "--global-toolchains",
        toolchainsFile.getAbsolutePath());
  }

  private boolean assertGetEffectiveJvmFallbackUsesToolchains(ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }

    MavenSession session = executionEvent.getSession();
    String effectiveJvm = MavenUtils.getEffectiveJvmFallback(session, mojoExecution);
    assertNotNull(effectiveJvm);
    assertTrue(effectiveJvm.endsWith("/my-jdk-home/bin/java"));
    return true;
  }

  /**
   * "jdkHome" in toolchains.xml has to point to an existing folder, so this method processes
   * toolchains template, substituting the path to the real my-jdk-home directory.
   */
  private static File createToolchainsFile()
      throws URISyntaxException, IOException, TemplateException {
    File toolchainJdkHome = new File(MavenUtilsTest.class.getResource("my-jdk-home").toURI());
    Map<String, String> replacements =
        Collections.singletonMap("my_jdk_home_path", toolchainJdkHome.getAbsolutePath());

    File toolchainsFile = WORKING_DIRECTORY.resolve("toolchains.xml").toFile();
    try (FileWriter toolchainsFileWriter = new FileWriter(toolchainsFile)) {
      Template coveragesTemplate = FREEMARKER.getTemplate("sampleToolchains.ftl");
      coveragesTemplate.process(replacements, toolchainsFileWriter);
    }
    return toolchainsFile;
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetForkedJvmPath(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    executeMaven(
        this::assertGetForkedJvmPath,
        "samplePomJacoco.xml",
        String.format(
            "org.apache.maven.plugins:maven-surefire-plugin:%s:test", surefirePluginVersion));
  }

  private boolean assertGetForkedJvmPath(ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }
    MavenSession session = executionEvent.getSession();
    Path jvmPath = MavenUtils.getForkedJvmPath(session, mojoExecution);
    assertNotNull(jvmPath);
    assertTrue(jvmPath.toString().endsWith("/java"));
    return true;
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetClasspath(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    executeMaven(
        this::assertGetClasspath,
        "samplePom.xml",
        String.format(
            "org.apache.maven.plugins:maven-surefire-plugin:%s:test", surefirePluginVersion));
  }

  private void assertClasspath(Collection<Path> classpath, String... suffixes) {
    assertNotNull(classpath);
    assertEquals(suffixes.length, classpath.size());

    for (String suffix : suffixes) {
      assertFalse(
          classpath.stream().noneMatch(c -> c.toString().endsWith(suffix)),
          "Missing entry: " + suffix);
    }
  }

  private boolean assertGetClasspath(ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }

    MavenSession session = executionEvent.getSession();
    List<Path> classpath = MavenUtils.getClasspath(session, mojoExecution);
    assertClasspath(
        classpath,
        "/test-classes",
        "/classes",
        "/junit-4.13.2.jar",
        "/hamcrest-core-1.3.jar",
        "/commons-lang3-3.17.0.jar");
    return true;
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetClasspathConsidersAdditionalClasspathDependencies(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    assumeTrue(surefirePluginVersion.compareTo(SUREFIRE_3_2_0) >= 0);
    executeMaven(
        this::assertGetClasspathConsidersAdditionalClasspathDependencies,
        "samplePomAdditionalClasspathDependencies.xml",
        String.format(
            "org.apache.maven.plugins:maven-surefire-plugin:%s:test", surefirePluginVersion));
  }

  private boolean assertGetClasspathConsidersAdditionalClasspathDependencies(
      ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }

    MavenSession session = executionEvent.getSession();
    List<Path> classpath = MavenUtils.getClasspath(session, mojoExecution);
    assertClasspath(
        classpath,
        "/test-classes",
        "/classes",
        "/junit-4.13.2.jar",
        "/hamcrest-core-1.3.jar",
        "/commons-io-2.16.1.jar");
    return true;
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetClasspathConsidersAdditionalClasspathElements(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    executeMaven(
        this::assertGetClasspathConsidersAdditionalClasspathElements,
        "samplePomAdditionalClasspathElements.xml",
        String.format(
            "org.apache.maven.plugins:maven-surefire-plugin:%s:test", surefirePluginVersion));
  }

  private boolean assertGetClasspathConsidersAdditionalClasspathElements(
      ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }

    MavenSession session = executionEvent.getSession();
    List<Path> classpath = MavenUtils.getClasspath(session, mojoExecution);
    assertClasspath(
        classpath,
        "/test-classes",
        "/classes",
        "/junit-4.13.2.jar",
        "/hamcrest-core-1.3.jar",
        "/path/to/additional/classpath/element",
        "/path/to/another/additional/classpath/element");
    return true;
  }

  @ParameterizedTest
  @MethodSource("surefireVersions")
  public void testGetContainer(
      ComparableVersion surefirePluginVersion, ComparableVersion minRequiredMavenVersion)
      throws Exception {
    assumeTrue(
        minRequiredMavenVersion.compareTo(getCurrentMavenVersion()) <= 0,
        "Newer maven version required to run chosen version of Surefire plugin");
    executeMaven(
        this::assertGetContainer,
        "samplePom.xml",
        String.format(
            "org.apache.maven.plugins:maven-surefire-plugin:%s:test", surefirePluginVersion));
  }

  private boolean assertGetContainer(ExecutionEvent executionEvent) {
    MojoExecution mojoExecution = executionEvent.getMojoExecution();
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return false;
    }
    MavenSession session = executionEvent.getSession();
    PlexusContainer container = MavenUtils.getContainer(session);
    assertNotNull(container);
    return true;
  }
}
