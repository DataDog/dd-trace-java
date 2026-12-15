package datadog.smoketest;

import datadog.environment.JavaVirtualMachine;
import datadog.environment.OperatingSystem;
import datadog.trace.civisibility.CiVisibilitySmokeTest;
import datadog.trace.util.ComparableVersion;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.gradle.internal.impldep.org.apache.commons.io.FileUtils;
import org.gradle.util.GradleVersion;
import org.gradle.wrapper.Download;
import org.gradle.wrapper.GradleUserHomeLookup;
import org.gradle.wrapper.Install;
import org.gradle.wrapper.PathAssembler;
import org.gradle.wrapper.WrapperConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class AbstractGradleTest extends CiVisibilitySmokeTest {

  private static final Properties TOOL_VERSIONS = loadToolVersions();
  protected static final String LATEST_GRADLE_VERSION = toolVersion("gradle.latest");

  // Gradle's default timeout is 10s
  private static final int GRADLE_DISTRIBUTION_NETWORK_TIMEOUT = 30_000;

  // test resources use this instead of ".gradle" to avoid unwanted evaluation
  private static final String GRADLE_TEST_RESOURCE_EXTENSION = ".gradleTest";
  private static final String GRADLE_REGULAR_EXTENSION = ".gradle";

  private static final ComparableVersion GRADLE_9 = new ComparableVersion("9.0.0");

  // Gradle daemons may keep file handles on their temp directory open for a short while after being
  // stopped; retry a few times to give them a chance to release before giving up.
  private static final int TEMP_DIR_CLEANUP_RETRIES = 10;
  private static final long TEMP_DIR_CLEANUP_RETRY_DELAY_MILLIS = 200;

  private final Map<String, Path> installedDistributions = new HashMap<>();

  @TempDir protected Path projectFolder;

  protected final MockBackend mockBackend = new MockBackend();

  @BeforeEach
  void resetMockBackend() {
    mockBackend.reset();
  }

  @AfterEach
  void reportForkedJvmCrashes() {
    reportJvmCrashLogs(projectFolder);
  }

  @AfterAll
  void closeMockBackend() throws Exception {
    mockBackend.close();
  }

  /**
   * Sometimes Gradle Test Kit or the wrapper fails because it cannot download the required Gradle
   * distribution due to intermittent network issues. This method performs the download manually (if
   * needed) with increased timeout (30s vs default 10s) into the outer Gradle user home. Retry
   * logic (3 retries) is already present in {@code org.gradle.wrapper.Install}.
   *
   * @return path to the unpacked Gradle installation directory, or {@code null} if pre-installation
   *     failed
   */
  protected Path ensureDependenciesDownloaded(String gradleVersion) {
    Path cached = installedDistributions.get(gradleVersion);
    if (cached != null && Files.isDirectory(cached)) {
      return cached;
    }
    try {
      org.gradle.wrapper.Logger logger = new org.gradle.wrapper.Logger(false);
      Download download =
          new Download(
              logger,
              "Gradle Tooling API",
              GradleVersion.current().getVersion(),
              GRADLE_DISTRIBUTION_NETWORK_TIMEOUT);

      // Gradle TestKit installs distributions in the Gradle user home of the current JVM
      java.io.File userHomeDir = GradleUserHomeLookup.gradleUserHome();
      java.io.File projectDir = projectFolder.toFile();
      Install install = new Install(logger, download, new PathAssembler(userHomeDir, projectDir));

      WrapperConfiguration configuration = new WrapperConfiguration();
      configuration.setDistribution(GradleDistribution.uriFor(gradleVersion));
      configuration.setNetworkTimeout(GRADLE_DISTRIBUTION_NETWORK_TIMEOUT);

      // This will download distribution (if not downloaded yet to userHomeDir) and verify its SHA.
      java.io.File distDir = install.createDist(configuration);
      if (distDir != null && distDir.isDirectory()) {
        Path distPath = distDir.toPath();
        installedDistributions.put(gradleVersion, distPath);
        return distPath;
      }
    } catch (Exception e) {
      System.out.println(
          "Failed to install Gradle distribution, will proceed to run test kit hoping for the best: "
              + e);
    }
    return null;
  }

  protected static Path outerGradleCachesDir() {
    Path cachesDir = GradleUserHomeLookup.gradleUserHome().toPath().resolve("caches");
    return Files.isDirectory(cachesDir) ? cachesDir : null;
  }

  /**
   * Symlinks {@code <targetGradleUserHome>/wrapper/dists} to the outer Gradle user home's {@code
   * wrapper/dists} directory so nested Gradle builds reuse already-downloaded distributions without
   * sharing daemon state or {@code gradle.properties}. Best-effort: falls back to local unpacking
   * if symlinks are unsupported on the current platform.
   */
  protected static void symlinkWrapperDists(Path targetGradleUserHome) throws IOException {
    Path outerDists =
        GradleUserHomeLookup.gradleUserHome().toPath().resolve("wrapper").resolve("dists");
    Files.createDirectories(outerDists);
    Path wrapperDir = targetGradleUserHome.resolve("wrapper");
    Files.createDirectories(wrapperDir);
    Path distsLink = wrapperDir.resolve("dists");
    if (Files.exists(distsLink)) {
      return;
    }
    try {
      Files.createSymbolicLink(distsLink, outerDists);
    } catch (UnsupportedOperationException | IOException e) {
      System.err.println(
          "Could not symlink wrapper/dists to "
              + outerDists
              + "; distributions will be unpacked locally: "
              + e);
    }
  }

  /** Unlinks {@code <targetGradleUserHome>/wrapper/dists} if it was symlinked. */
  protected static void unlinkWrapperDists(Path targetGradleUserHome) {
    if (targetGradleUserHome == null) {
      return;
    }
    Path distsLink = targetGradleUserHome.resolve("wrapper").resolve("dists");
    try {
      if (Files.isSymbolicLink(distsLink)) {
        Files.deleteIfExists(distsLink);
      }
    } catch (IOException e) {
      System.err.println("Failed to unlink wrapper/dists symlink during cleanup: " + e);
    }
  }

  /**
   * Recursively deletes a directory that a Gradle daemon has been writing into, on a best-effort
   * basis. We delete it ourselves (rather than letting JUnit's {@code @TempDir} cleanup do it at
   * class teardown) because a daemon may not have released its file handles on {@code
   * caches/<version>} by the time the recursive delete runs, which makes the delete fail with a
   * {@link java.nio.file.DirectoryNotEmptyException}.
   */
  protected static void deleteTempDirectoryQuietly(Path directory) {
    if (directory == null) {
      return;
    }
    for (int attempt = 0;
        attempt < TEMP_DIR_CLEANUP_RETRIES && Files.exists(directory);
        attempt++) {
      FileUtils.deleteQuietly(directory.toFile());
      if (!Files.exists(directory)) {
        return;
      }
      try {
        Thread.sleep(TEMP_DIR_CLEANUP_RETRY_DELAY_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    if (Files.exists(directory)) {
      System.err.println(
          "WARNING: could not fully delete temp directory "
              + directory
              + " after stopping Gradle daemons; leaving it for the OS to reap. "
              + "A Gradle daemon likely still holds a file handle on it.");
    }
  }

  /** Kills the Gradle daemons whose logs live under {@code testKitDir}, on a best-effort basis. */
  protected static void killGradleDaemonsIn(Path testKitDir) {
    if (testKitDir == null || !Files.exists(testKitDir)) {
      return;
    }
    boolean windows = OperatingSystem.isWindows();
    try (Stream<Path> files = Files.walk(testKitDir)) {
      files
          .filter(Files::isRegularFile)
          .forEach(file -> {
            String name = file.getFileName().toString();
            if (!name.startsWith("daemon-") || !name.endsWith(".out.log")) {
              return;
            }
            String pid = name.substring("daemon-".length(), name.length() - ".out.log".length());
            if (!pid.matches("\\d+")) {
              // skip the UUID fallback Gradle uses when the PID is unavailable
              return;
            }
            ProcessBuilder kill =
                windows
                    ? new ProcessBuilder("taskkill", "/F", "/PID", pid)
                    : new ProcessBuilder("kill", pid);
            try {
              kill.redirectErrorStream(true).start().waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            } catch (Exception e) {
              // best effort — the daemon may already be stopped
            }
          });
    } catch (Exception e) {
      // best effort — failing to enumerate daemon logs must not fail the test run
    }
  }

  private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\$\\{(.+?)\\}");

  protected void givenGradleProjectFiles(String projectFilesSources) throws IOException {
    givenGradleProjectFiles(projectFilesSources, Collections.emptyMap());
  }

  protected void givenGradleProjectFiles(
      String projectFilesSources, Map<String, Map<String, String>> replacementsByFileName)
      throws IOException {
    Path projectResourcesPath;
    try {
      projectResourcesPath =
          Paths.get(this.getClass().getClassLoader().getResource(projectFilesSources).toURI());
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
    FileUtils.copyDirectory(projectResourcesPath.toFile(), projectFolder.toFile());

    Files.walkFileTree(
        projectFolder,
        new SimpleFileVisitor<Path>() {
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
              throws IOException {
            Map<String, String> replacements =
                replacementsByFileName.get(file.getFileName().toString());
            if (replacements != null) {
              String fileContents = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
              Matcher matcher = PLACEHOLDER_PATTERN.matcher(fileContents);

              StringBuffer result = new StringBuffer();
              while (matcher.find()) {
                String propertyName = matcher.group(1);
                String replacement = replacements.getOrDefault(propertyName, matcher.group(0));
                matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
              }
              matcher.appendTail(result);

              Files.write(file, result.toString().getBytes(StandardCharsets.UTF_8));
            }

            if (file.toString().endsWith(GRADLE_TEST_RESOURCE_EXTENSION)) {
              Path fileWithFixedExtension =
                  Paths.get(
                      file.toString()
                          .replace(GRADLE_TEST_RESOURCE_EXTENSION, GRADLE_REGULAR_EXTENSION));
              Files.move(file, fileWithFixedExtension);
            }

            return FileVisitResult.CONTINUE;
          }
        });

    // creating empty .git directory so that the tracer could detect projectFolder as repo root
    Files.createDirectory(projectFolder.resolve(".git"));
  }

  protected void givenGradleVersionIsCompatibleWithCurrentJvm(String gradleVersion) {
    Assumptions.assumeTrue(
        isSupported(new ComparableVersion(gradleVersion)),
        "Current JVM does not support Gradle version " + gradleVersion);
  }

  private static boolean isSupported(ComparableVersion gradleVersion) {
    // https://docs.gradle.org/current/userguide/compatibility.html
    // TODO: remove once Gradle supports running on JDK 27.
    if (JavaVirtualMachine.isJavaVersionAtLeast(27)) {
      return false;
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(26)) {
      return gradleVersion.compareTo(new ComparableVersion("9.4")) >= 0;
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(25)) {
      return gradleVersion.compareTo(new ComparableVersion("9.1")) >= 0;
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(24)) {
      return gradleVersion.compareTo(new ComparableVersion("8.14")) >= 0;
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(21)) {
      return gradleVersion.compareTo(new ComparableVersion("8.4")) >= 0;
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(20)) {
      return gradleVersion.compareTo(new ComparableVersion("8.1")) >= 0;
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(19)) {
      return gradleVersion.compareTo(new ComparableVersion("7.6")) >= 0;
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(18)) {
      return gradleVersion.compareTo(new ComparableVersion("7.5")) >= 0;
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(17)) {
      return gradleVersion.compareTo(new ComparableVersion("7.3")) >= 0;
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(16)) {
      return isWithin(gradleVersion, new ComparableVersion("7.0"), GRADLE_9);
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(15)) {
      return isWithin(gradleVersion, new ComparableVersion("6.7"), GRADLE_9);
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(14)) {
      return isWithin(gradleVersion, new ComparableVersion("6.3"), GRADLE_9);
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(13)) {
      return isWithin(gradleVersion, new ComparableVersion("6.0"), GRADLE_9);
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(12)) {
      return isWithin(gradleVersion, new ComparableVersion("5.4"), GRADLE_9);
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(11)) {
      return isWithin(gradleVersion, new ComparableVersion("5.0"), GRADLE_9);
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(10)) {
      return isWithin(gradleVersion, new ComparableVersion("4.7"), GRADLE_9);
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(9)) {
      return isWithin(gradleVersion, new ComparableVersion("4.3"), GRADLE_9);
    } else if (JavaVirtualMachine.isJavaVersionAtLeast(8)) {
      return isWithin(gradleVersion, new ComparableVersion("2.0"), GRADLE_9);
    }
    return false;
  }

  private static boolean isWithin(
      ComparableVersion version,
      ComparableVersion lowerInclusive,
      ComparableVersion upperExclusive) {
    return version.compareTo(lowerInclusive) >= 0 && version.compareTo(upperExclusive) < 0;
  }

  protected void givenConfigurationCacheIsCompatibleWithCurrentPlatform(
      boolean configurationCacheEnabled) {
    if (configurationCacheEnabled) {
      Assumptions.assumeFalse(
          JavaVirtualMachine.isIbm8(), "Configuration cache is not compatible with IBM 8");
    }
  }

  private static Properties loadToolVersions() {
    Properties properties = new Properties();
    try (InputStream stream =
        AbstractGradleTest.class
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

  protected static String toolVersion(String key) {
    String value = TOOL_VERSIONS.getProperty(key);
    if (value == null) {
      throw new IllegalStateException(
          "Missing '"
              + key
              + "' in latest-tool-versions.properties; re-run the "
              + "update-smoke-test-latest-versions workflow.");
    }
    return value;
  }
}
