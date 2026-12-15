package datadog.smoke;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HelloPluginFunctionalTest {

  @TempDir Path testProjectDir;
  private File buildFile;

  @BeforeEach
  void setUp() throws IOException {
    buildFile = testProjectDir.resolve("build.gradle").toFile();
    Files.write(
        buildFile.toPath(),
        "plugins { id 'datadog.smoke.helloplugin' }".getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void pluginPrintsHelloMessageOnGradle85() {
    Path gradleUserHomeDir =
        Paths.get(requireNonNull(System.getenv("GRADLE_USER_HOME"), "GRADLE_USER_HOME"));
    GradleRunner runner =
        GradleRunner.create()
            .withProjectDir(testProjectDir.toFile())
            .withTestKitDir(gradleUserHomeDir.toFile())
            .withPluginClasspath()
            .withArguments("hello", "--stacktrace")
            .withEnvironment(sanitizedGradleEnvironment(gradleUserHomeDir))
            .forwardOutput();
    String gradleInstallationDir = System.getenv("GRADLE_INSTALLATION_DIR");
    if (gradleInstallationDir != null && !gradleInstallationDir.isEmpty()) {
      runner.withGradleInstallation(new File(gradleInstallationDir));
    } else {
      String gradleDistributionUrl =
          requireNonNull(System.getenv("GRADLE_DISTRIBUTION_URL"), "GRADLE_DISTRIBUTION_URL");
      runner.withGradleDistribution(URI.create(gradleDistributionUrl));
    }
    BuildResult result = runner.build();

    assertTrue(result.getOutput().contains("Hello from my plugin!"));
  }

  private static Map<String, String> sanitizedGradleEnvironment(Path gradleUserHomeDir) {
    Map<String, String> environment = new HashMap<>(System.getenv());
    environment.put("GRADLE_ARGS", "");
    environment.put("GRADLE_OPTS", "");
    environment.put("GRADLE_USER_HOME", gradleUserHomeDir.toString());
    return environment;
  }
}
