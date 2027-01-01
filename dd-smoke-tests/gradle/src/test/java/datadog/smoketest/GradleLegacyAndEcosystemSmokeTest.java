package datadog.smoketest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import datadog.environment.JavaVirtualMachine;
import datadog.environment.OperatingSystem;
import datadog.trace.api.civisibility.config.TestFQN;
import datadog.trace.civisibility.CiVisibilityTableTestConverters;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.gradle.testkit.runner.BuildResult;
import org.junit.jupiter.api.Assumptions;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverterSources;

/**
 * Gradle Daemon smoke tests exercising legacy Gradle versions ({@code oldest}, 7.6.4) and
 * heavyweight ecosystem scenarios (Gradle Plugin TestKit and Robolectric). Grouped together to
 * balance 4-way parallel fork execution while reusing a single {@code latest} daemon across the
 * plugin and Robolectric tests.
 */
@TypeConverterSources(CiVisibilityTableTestConverters.class)
class GradleLegacyAndEcosystemSmokeTest extends AbstractGradleDaemonSmokeTest {
  @TableTest({
      "scenario                    | gradleVersion | projectName                         "
      + "             | successExpected | expectedTraces | expectedCoverages",
      "succeed-old-gradle-oldest   | oldest        | test-succeed-old-gradle             "
      + "             | true            | 5              | 1                ",
      "succeed-legacy              | 7.6.4         | test-succeed-legacy-instrumentation "
      + "             | true            | 5              | 1                ",
      "succeed-multi-module-legacy | 7.6.4         | test-succeed-multi-module-legacy-"
      + "instrumentation | true            | 7              | 2                ",
      "succeed-multi-forks-legacy  | 7.6.4         | test-succeed-multi-forks-legacy-"
      + "instrumentation  | true            | 6              | 2                ",
      "skip-legacy                 | 7.6.4         | test-skip-legacy-instrumentation    "
      + "             | true            | 2              | 0                ",
      "failed-legacy               | 7.6.4         | test-failed-legacy-instrumentation  "
      + "             | false           | 4              | 0                ",
      "corrupted-config-legacy     | 7.6.4         | test-corrupted-config-legacy-"
      + "instrumentation     | false           | 1              | 0                "
  })
  void testLegacy(
      String gradleVersion,
      String projectName,
      boolean successExpected,
      int expectedTraces,
      int expectedCoverages
  ) throws IOException {
    // Jacoco plugin does not work with OpenJ9 in older Gradle versions
    Assumptions.assumeFalse(
        JavaVirtualMachine.isJ9(),
        "Jacoco plugin does not work with OpenJ9 in older Gradle versions"
    );
    runGradleTest(
        gradleVersion,
        projectName,
        false,
        successExpected,
        false,
        expectedTraces,
        expectedCoverages
    );
  }

  @TableTest({
    "scenario              | gradleVersion",
    "modular-werror-legacy | 7.6.4        "
  })
  void testModularWerror(String gradleVersion) throws IOException {
    // Jacoco plugin does not work with OpenJ9 in older Gradle versions; still run the test
    // to verify JPMS modular -Werror compilation, compiler-plugin initialization, and test
    // metadata.
    runModularWerrorTest(gradleVersion, false, !JavaVirtualMachine.isJ9());
  }

  @TableTest({
    "scenario       | gradleVersion | verificationEnabled",
    "legacy-default | 7.6.4         | false              ",
    "legacy-enabled | 7.6.4         | true               "
  })
  void testInjectedDependencyVerification(String gradleVersion, boolean verificationEnabled)
      throws IOException {
    runInjectedDependencyVerification(gradleVersion, verificationEnabled);
  }

  @TableTest({
      "scenario              | gradleVersion | projectName                         | "
      + "flakyTests                                                                        "
      + "                                                        | expectedOrder           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "             | eventsNumber",
      "junit4-ordering-7.6.4 | 7.6.4         | test-succeed-junit-4-class-ordering | "
      + "['datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke.TestSucceedB:test_"
      + "succeed_another', 'datadog.smoke.TestSucceedA:test_succeed'] | ['datadog.smoke."
      + "TestSucceedC:test_succeed', 'datadog.smoke.TestSucceedC:test_succeed_another', "
      + "'datadog.smoke.TestSucceedA:test_succeed_another', 'datadog.smoke.TestSucceedA:"
      + "test_succeed', 'datadog.smoke.TestSucceedB:test_succeed', 'datadog.smoke."
      + "TestSucceedB:test_succeed_another'] | 15          "
  })
  void testJunit4ClassOrdering(
      String gradleVersion,
      String projectName,
      List<TestFQN> flakyTests,
      List<TestFQN> expectedOrder,
      int eventsNumber
  ) throws IOException {
    runJunit4ClassOrdering(gradleVersion, projectName, flakyTests, expectedOrder, eventsNumber);
  }

  @TableTest({
      "scenario                   | gradleVersion | projectName                     | "
      + "configurationCache | successExpected | flakyRetries | expectedTraces | "
      + "expectedCoverages",
      "succeed-gradle-plugin-test | latest        | test-succeed-gradle-plugin-test | "
      + "false              | true            | false        | 5              | 0          "
      + "      "
  })
  void testGradlePlugin(
      String gradleVersion,
      String projectName,
      boolean configurationCache,
      boolean successExpected,
      boolean flakyRetries,
      int expectedTraces,
      int expectedCoverages
  ) throws IOException {
    runGradleTest(
        gradleVersion,
        projectName,
        configurationCache,
        successExpected,
        flakyRetries,
        expectedTraces,
        expectedCoverages
    );
  }

  @TableTest({
      "scenario           | gradleVersion | robolectricVersion | expectedVersion | "
      + "projectName              | expectedTraces",
      "robolectric-4.16   | latest        | 4.16.1             | 4.16.1          | test-"
      + "succeed-robolectric | 7             ",
      "robolectric-latest | latest        | +                  | any             | test-"
      + "succeed-robolectric | 7             "
  })
  void testRobolectric(
      String gradleVersion,
      String robolectricVersion,
      String expectedVersion,
      String projectName,
      int expectedTraces
  ) throws IOException {
    Assumptions.assumeTrue(
        JavaVirtualMachine.isJavaVersionBetween(17, 22),
        "Robolectric supports JDK 17-21"
    );
    Assumptions.assumeFalse(
        OperatingSystem.architecture().isArm64(),
        "Robolectric does not support arm64 (missing native runtime binaries, follow https:"
        + "//github.com/robolectric/robolectric/issues/9166)"
    );

    gradleVersion = resolveVersion(gradleVersion);
    givenGradleVersionIsCompatibleWithCurrentJvm(gradleVersion);
    givenGradleVersionIsSupportedByCurrentGradleTestKit(gradleVersion);
    givenGradleProjectFiles(projectName);
    givenGradleProjectProperties();
    ensureDependenciesDownloaded(gradleVersion);

    Map<String, String> additionalEnvVars =
        Collections.singletonMap("SMOKE_TEST_ROBOLECTRIC_VERSION", robolectricVersion);
    BuildResult buildResult = runGradleTests(gradleVersion, true, false, additionalEnvVars);
    assertBuildSuccessful(buildResult);

    List<? extends Map<?, ?>> events = mockBackend.waitForEvents(expectedTraces);
    assertRobolectricVersion(events, expectedVersion);
    verifyEventsAndCoverages(
        projectName,
        "gradle",
        gradleVersion,
        events,
        mockBackend.waitForCoverages(0),
        Collections.singletonList("content.meta.['test.android.robolectric.version']")
    );
  }

  private static void assertRobolectricVersion(
      List<? extends Map<?, ?>> events,
      String expectedVersion
  ) {
    int taggedEvents = 0;
    for (Map<?, ?> event : events) {
      Object content = event.get("content");
      if (!(content instanceof Map)) {
        continue;
      }
      Object meta = ((Map<?, ?>) content).get("meta");
      if (!(meta instanceof Map)) {
        continue;
      }
      Object version = ((Map<?, ?>) meta).get("test.android.robolectric.version");
      if (version != null) {
        if (!"any".equals(expectedVersion)) {
          assertEquals(expectedVersion, version);
        }
        taggedEvents++;
      }
    }
    assertEquals(2, taggedEvents);
  }
}
