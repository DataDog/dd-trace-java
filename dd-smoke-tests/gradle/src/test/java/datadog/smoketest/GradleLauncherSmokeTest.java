package datadog.smoketest;

import datadog.communication.util.IOUtils;
import datadog.trace.civisibility.utils.ShellCommandExecutor;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.gradle.wrapper.GradleUserHomeLookup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.opentest4j.AssertionFailedError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tabletest.junit.TableTest;

/**
 * This test runs Gradle Launcher with the Java Tracer injected and verifies that the tracer is
 * injected into the Gradle Daemon.
 */
class GradleLauncherSmokeTest extends AbstractGradleTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(GradleLauncherSmokeTest.class);

  private static final int GRADLE_BUILD_TIMEOUT_MILLIS = 90_000;
  private static final int GRADLE_STOP_TIMEOUT_MILLIS = 30_000;
  private static final int GRADLE_WRAPPER_RETRIES = 3;

  private static final String[] WRAPPER_FILES = {
    "gradlew",
    "gradlew.bat",
    "gradle/wrapper/gradle-wrapper.jar",
    "gradle/wrapper/gradle-wrapper.properties"
  };

  private static final String JAVA_HOME = buildJavaHome();

  private Path gradleUserHome;
  private Path wrapperCacheDir;
  private final Set<String> exercisedVersions = new LinkedHashSet<>();

  @BeforeAll
  void setUpGradleUserHome() throws IOException {
    gradleUserHome = Files.createTempDirectory("gradle-launcher-home-");
    wrapperCacheDir = Files.createTempDirectory("gradle-wrapper-cache-");
  }

  /**
   * Stops any remaining Gradle daemons through Gradle's own daemon registry (scoped to this private
   * {@link #gradleUserHome} and each exercised Gradle version) once all launcher scenarios finish,
   * rather than invoking {@code ./gradlew --stop} after every row.
   */
  @AfterAll
  void cleanupGradleUserHome() {
    stopExercisedGradleDaemons();
    deleteTempDirectoryQuietly(gradleUserHome);
    deleteTempDirectoryQuietly(wrapperCacheDir);
  }

  private void stopExercisedGradleDaemons() {
    if (gradleUserHome == null || wrapperCacheDir == null) {
      return;
    }
    for (String gradleVersion : exercisedVersions) {
      Path cachedVersionDir = wrapperCacheDir.resolve(gradleVersion);
      Path daemonVersionDir = gradleUserHome.resolve("daemon").resolve(gradleVersion);
      if (!Files.isRegularFile(cachedVersionDir.resolve("gradlew"))
          || !Files.isDirectory(daemonVersionDir)) {
        continue;
      }
      Map<String, String> env = new HashMap<>();
      env.put("JAVA_HOME", JAVA_HOME);
      env.put("GRADLE_USER_HOME", gradleUserHome.toString());
      disableCdsOnLinuxArm64(env);
      env.put("GRADLE_ARGS", "");
      env.put("GRADLE_OPTS", "");
      ShellCommandExecutor shellCommandExecutor =
          new ShellCommandExecutor(cachedVersionDir.toFile(), GRADLE_STOP_TIMEOUT_MILLIS, env);
      try {
        shellCommandExecutor.executeCommand(IOUtils::readFully, "./gradlew", "--stop");
      } catch (Exception e) {
        // Best-effort: a failure here should not fail the test run.
        LOGGER.warn("Failed to stop Gradle {} daemon during cleanup", gradleVersion, e);
      }
    }
  }

  @TableTest({
    "scenario                 | gradleVersion | gradleDaemonCmdLineParams         ",
    "6.6.1-from-gradle-props  | 6.6.1         |                                   ",
    "6.6.1-from-cmd-line      | 6.6.1         | -Duser.country=VALUE_FROM_CMD_LINE",
    "7.6.4-from-gradle-props  | 7.6.4         |                                   ",
    "7.6.4-from-cmd-line      | 7.6.4         | -Duser.country=VALUE_FROM_CMD_LINE",
    "8.11.1-from-gradle-props | 8.11.1        |                                   ",
    "8.11.1-from-cmd-line     | 8.11.1        | -Duser.country=VALUE_FROM_CMD_LINE",
    "latest-from-gradle-props | latest        |                                   ",
    "latest-from-cmd-line     | latest        | -Duser.country=VALUE_FROM_CMD_LINE"
  })
  void testGradleLauncherInjectsTracerIntoGradleDaemon(
      String gradleVersion, String gradleDaemonCmdLineParams) throws Exception {
    String resolvedGradleVersion =
        "latest".equals(gradleVersion) ? LATEST_GRADLE_VERSION : gradleVersion;
    String cmdLineParams =
        (gradleDaemonCmdLineParams == null || gradleDaemonCmdLineParams.isEmpty())
            ? null
            : gradleDaemonCmdLineParams;

    givenGradleVersionIsCompatibleWithCurrentJvm(resolvedGradleVersion);
    Path outerDistDir = ensureDependenciesDownloaded(resolvedGradleVersion);
    seedPrivateWrapperDist(gradleUserHome, outerDistDir);

    Map<String, Map<String, String>> replacements = new HashMap<>();
    Map<String, String> versionMap = new HashMap<>();
    versionMap.put("gradle-version", resolvedGradleVersion);
    versionMap.put(
        "gradle-distribution-url", GradleDistribution.uriPropertiesValueFor(resolvedGradleVersion));
    replacements.put("gradle-wrapper.properties", versionMap);
    givenGradleProjectFiles("test-gradle-wrapper", replacements);
    // we want to check that instrumentation works with different wrapper versions too
    givenGradleWrapper(resolvedGradleVersion);
    exercisedVersions.add(resolvedGradleVersion);

    String output = whenRunningGradleLauncherWithJavaTracerInjected(cmdLineParams);

    gradleDaemonStartCommandContains(
        output,
        // Verify that the javaagent is injected into the Gradle Daemon start command.
        "-javaagent:" + AGENT_JAR,
        // Verify that existing Gradle Daemon JVM args are preserved: org.gradle.jvmargs provided
        // on the command line (if present), otherwise org.gradle.jvmargs from gradle.properties.
        // "user.country" is used, as Gradle will filter out properties it is not aware of.
        cmdLineParams != null ? cmdLineParams : "-Duser.country=VALUE_FROM_GRADLE_PROPERTIES_FILE");
  }

  private void givenGradleWrapper(String gradleVersion) throws Exception {
    Path cachedVersionDir = wrapperCacheDir.resolve(gradleVersion);
    if (Files.isDirectory(cachedVersionDir)) {
      copyWrapperFiles(cachedVersionDir, projectFolder);
      return;
    }

    Map<String, String> env = new HashMap<>();
    env.put("JAVA_HOME", JAVA_HOME);
    env.put("GRADLE_USER_HOME", gradleUserHome.toString());
    disableCdsOnLinuxArm64(env);
    // Avoid inheriting CI Gradle launcher settings that might be incompatible with this wrapper.
    env.put("GRADLE_ARGS", "");
    env.put("GRADLE_OPTS", "");
    ShellCommandExecutor shellCommandExecutor =
        new ShellCommandExecutor(projectFolder.toFile(), GRADLE_BUILD_TIMEOUT_MILLIS, env);

    for (int attempt = 0; attempt < GRADLE_WRAPPER_RETRIES; attempt++) {
      try {
        shellCommandExecutor.executeCommand(
            IOUtils::readFully,
            "./gradlew",
            "--no-daemon",
            "wrapper",
            "--gradle-version",
            gradleVersion);
        GradleDistribution.rewriteWrapperDistributionUrl(projectFolder, gradleVersion);
        cacheWrapperFiles(projectFolder, cachedVersionDir);
        return;
      } catch (ShellCommandExecutor.ShellCommandFailedException e) {
        LOGGER.warn("Failed gradle wrapper resolution with exception: ", e);
        Thread.sleep(2000); // small delay for rapid retries on network issues
      }
    }
    throw new AssertionError(
        "Tried " + GRADLE_WRAPPER_RETRIES + " times to execute gradle wrapper command and failed");
  }

  /**
   * Seeds a test-owned copy of {@code outerDistDir} inside {@code
   * <targetGradleUserHome>/wrapper/dists} using hardlinks (falling back to regular file copies
   * across filesystems) so the wrapper skips network downloads while keeping Gradle's own wrapper
   * cleanup strictly inside {@code targetGradleUserHome}.
   */
  private static void seedPrivateWrapperDist(Path targetGradleUserHome, Path outerDistDir) {
    if (targetGradleUserHome == null || outerDistDir == null || !Files.isDirectory(outerDistDir)) {
      return;
    }
    Path outerDistsRoot =
        GradleUserHomeLookup.gradleUserHome()
            .toPath()
            .toAbsolutePath()
            .normalize()
            .resolve("wrapper")
            .resolve("dists");
    Path normalizedOuterDistDir = outerDistDir.toAbsolutePath().normalize();
    Path outerChecksumDir = normalizedOuterDistDir.getParent();
    if (outerChecksumDir == null
        || !outerChecksumDir.startsWith(outerDistsRoot)
        || !hasOkMarker(outerChecksumDir)) {
      return;
    }
    Path relativeChecksumDir = outerDistsRoot.relativize(outerChecksumDir);
    Path targetChecksumDir =
        targetGradleUserHome.resolve("wrapper").resolve("dists").resolve(relativeChecksumDir);
    Path targetDistDir = targetChecksumDir.resolve(normalizedOuterDistDir.getFileName());
    if (hasOkMarker(targetChecksumDir) && Files.isDirectory(targetDistDir)) {
      return;
    }
    try {
      Files.createDirectories(targetChecksumDir);
      mirrorDirectory(normalizedOuterDistDir, targetDistDir);
      try (Stream<Path> entries = Files.list(outerChecksumDir)) {
        for (Path entry : entries.collect(Collectors.toList())) {
          String fileName = entry.getFileName().toString();
          if (fileName.endsWith(".ok") && Files.isRegularFile(entry)) {
            Path targetMarker = targetChecksumDir.resolve(fileName);
            if (!Files.exists(targetMarker)) {
              Files.createFile(targetMarker);
            }
          }
        }
      }
    } catch (IOException e) {
      deleteTempDirectoryQuietly(targetChecksumDir);
      LOGGER.warn(
          "Could not seed private wrapper distribution from {}; wrapper will download locally",
          outerDistDir,
          e);
    }
  }

  private static boolean hasOkMarker(Path checksumDir) {
    if (!Files.isDirectory(checksumDir)) {
      return false;
    }
    try (Stream<Path> entries = Files.list(checksumDir)) {
      return entries.anyMatch(
          entry -> Files.isRegularFile(entry) && entry.getFileName().toString().endsWith(".ok"));
    } catch (IOException e) {
      return false;
    }
  }

  private static void mirrorDirectory(Path sourceRoot, Path targetRoot) throws IOException {
    boolean[] hardlinkSupported = {true};
    Files.walkFileTree(
        sourceRoot,
        new SimpleFileVisitor<Path>() {
          @Override
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
              throws IOException {
            Files.createDirectories(targetRoot.resolve(sourceRoot.relativize(dir)));
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
              throws IOException {
            Path target = targetRoot.resolve(sourceRoot.relativize(file));
            if (Files.exists(target)) {
              return FileVisitResult.CONTINUE;
            }
            if (hardlinkSupported[0]) {
              try {
                Files.createLink(target, file);
                return FileVisitResult.CONTINUE;
              } catch (UnsupportedOperationException | IOException e) {
                hardlinkSupported[0] = false;
              }
            }
            Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES);
            return FileVisitResult.CONTINUE;
          }
        });
  }

  private static void cacheWrapperFiles(Path sourceProjectDir, Path cachedVersionDir)
      throws IOException {
    Path stagingDir = Files.createTempDirectory(cachedVersionDir.getParent(), "wrapper-staging-");
    try {
      copyWrapperFiles(sourceProjectDir, stagingDir);
      Files.move(stagingDir, cachedVersionDir);
    } catch (IOException e) {
      deleteTempDirectoryQuietly(stagingDir);
      throw e;
    }
  }

  private static void copyWrapperFiles(Path sourceDir, Path targetDir) throws IOException {
    for (String relativePath : WRAPPER_FILES) {
      Path source = sourceDir.resolve(relativePath);
      if (!Files.isRegularFile(source)) {
        continue;
      }
      Path target = targetDir.resolve(relativePath);
      Files.createDirectories(target.getParent());
      Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
      if ("gradlew".equals(relativePath)) {
        target.toFile().setExecutable(true);
      }
    }
  }

  private String whenRunningGradleLauncherWithJavaTracerInjected(String gradleDaemonCmdLineParams)
      throws Exception {
    Map<String, String> env = new HashMap<>();
    env.put("JAVA_HOME", JAVA_HOME);
    env.put("GRADLE_USER_HOME", gradleUserHome.toString());
    disableCdsOnLinuxArm64(env);
    env.put("GRADLE_ARGS", "");
    env.put("GRADLE_OPTS", "-javaagent:" + AGENT_JAR);
    env.put("DD_CIVISIBILITY_ENABLED", "true");
    env.put("DD_CIVISIBILITY_AGENTLESS_ENABLED", "true");
    env.put("DD_CIVISIBILITY_AGENTLESS_URL", mockBackend.getIntakeUrl());
    env.put("DD_CIVISIBILITY_GIT_UPLOAD_ENABLED", "false");
    env.put("DD_CIVISIBILITY_GIT_CLIENT_ENABLED", "false");
    env.put("DD_CODE_ORIGIN_FOR_SPANS_ENABLED", "false");
    env.put("DD_CIVISIBILITY_CODE_COVERAGE_ENABLED", "false");
    env.put("DD_API_KEY", "dummy");

    ShellCommandExecutor shellCommandExecutor =
        new ShellCommandExecutor(projectFolder.toFile(), GRADLE_BUILD_TIMEOUT_MILLIS, env);

    List<String> command = new ArrayList<>(Arrays.asList("./gradlew", "--no-daemon", "--info"));
    if (gradleDaemonCmdLineParams != null) {
      command.add("-Dorg.gradle.jvmargs=" + gradleDaemonCmdLineParams);
    }

    try {
      return shellCommandExecutor.executeCommand(
          IOUtils::readFully, command.toArray(new String[0]));
    } catch (Exception e) {
      System.out.println("==============================================================");
      System.out.println("Gradle Launcher execution failed with exception:\n " + e.getMessage());
      System.out.println("==============================================================");
      throw e;
    }
  }

  private static void gradleDaemonStartCommandContains(String buildOutput, String... tokens) {
    String daemonStartCommandLog = null;
    for (String line : buildOutput.split("\n")) {
      if (line.contains("Starting process 'Gradle build daemon'")) {
        daemonStartCommandLog = line;
        break;
      }
    }
    for (String token : tokens) {
      if (daemonStartCommandLog == null || !daemonStartCommandLog.contains(token)) {
        throw new AssertionFailedError(
            "Gradle Daemon start command does not contain " + token,
            token,
            String.valueOf(daemonStartCommandLog));
      }
    }
  }
}
