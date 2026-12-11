package datadog.trace.api.civisibility;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.civisibility.CiVisibilityBuildConfig.CI_VISIBILITY_BUILD_CONFIG_DESC;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import java.io.File;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class CiVisibilityBuildConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    CiVisibilityBuildConfig config = TestConfigs.create(CI_VISIBILITY_BUILD_CONFIG_DESC);

    assertTrue(config.buildInstrumentationEnabled());
    assertNull(config.agentJarUri());
    assertTrue(config.autoConfigurationEnabled());
    assertNull(config.additionalChildProcessJvmArgs());
    assertTrue(config.compilerPluginAutoConfigurationEnabled());
    assertEquals("0.2.5", config.compilerPluginVersion());
    assertEquals("0.8.16", config.jacocoPluginVersion());
    assertFalse(config.jacocoPluginVersionProvided());
    assertEquals(asList("main", "test"), config.gradleSourceSets());
    assertFalse(config.gradleDependencyVerificationEnabled());
    assertNull(config.debugPort());
    assertEquals("127.0.0.1", config.signalServerHost());
    assertEquals(0, config.signalServerPort());
    assertEquals(10_000, config.signalClientTimeoutMillis());
  }

  @Test
  void reportsTheDeclaredDefaults() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    TestConfigs.builder().reporter(reporter).build().load(CI_VISIBILITY_BUILD_CONFIG_DESC);

    assertEquals(
        asList(
            "DD_CIVISIBILITY_BUILD_INSTRUMENTATION_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_AGENT_JAR_URI 1 DEFAULT null",
            "DD_CIVISIBILITY_AUTO_CONFIGURATION_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_ADDITIONAL_CHILD_PROCESS_JVM_ARGS 1 DEFAULT null",
            "DD_CIVISIBILITY_COMPILER_PLUGIN_AUTO_CONFIGURATION_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_COMPILER_PLUGIN_VERSION 1 DEFAULT 0.2.5",
            "DD_CIVISIBILITY_JACOCO_PLUGIN_VERSION 1 DEFAULT null",
            "DD_CIVISIBILITY_GRADLE_SOURCESETS 1 DEFAULT [main, test]",
            "DD_CIVISIBILITY_GRADLE_DEPENDENCY_VERIFICATION_ENABLED 1 DEFAULT false",
            "DD_CIVISIBILITY_DEBUG_PORT 1 DEFAULT null",
            "DD_CIVISIBILITY_SIGNAL_SERVER_HOST 1 DEFAULT 127.0.0.1",
            "DD_CIVISIBILITY_SIGNAL_SERVER_PORT 1 DEFAULT 0",
            "DD_CIVISIBILITY_SIGNAL_CLIENT_TIMEOUT_MILLIS 1 DEFAULT 10000"),
        reporter.reports());
  }

  @Test
  void readsConfiguredValues() {
    CiVisibilityBuildConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_BUILD_INSTRUMENTATION_ENABLED", "false")
            .set("DD_CIVISIBILITY_AGENT_JAR_URI", "file:/tmp/agent.jar")
            .set("DD_CIVISIBILITY_AUTO_CONFIGURATION_ENABLED", "false")
            .set("DD_CIVISIBILITY_ADDITIONAL_CHILD_PROCESS_JVM_ARGS", "-Xmx1g")
            .set("DD_CIVISIBILITY_COMPILER_PLUGIN_AUTO_CONFIGURATION_ENABLED", "false")
            .set("DD_CIVISIBILITY_COMPILER_PLUGIN_VERSION", "1.0.0")
            .set("DD_CIVISIBILITY_JACOCO_PLUGIN_VERSION", "0.8.11")
            .set("DD_CIVISIBILITY_GRADLE_SOURCESETS", "main, integration")
            .set("DD_CIVISIBILITY_GRADLE_DEPENDENCY_VERIFICATION_ENABLED", "true")
            .set("DD_CIVISIBILITY_DEBUG_PORT", "5005")
            .set("DD_CIVISIBILITY_SIGNAL_SERVER_HOST", "localhost")
            .set("DD_CIVISIBILITY_SIGNAL_SERVER_PORT", "1234")
            .set("DD_CIVISIBILITY_SIGNAL_CLIENT_TIMEOUT_MILLIS", "500")
            .build()
            .load(CI_VISIBILITY_BUILD_CONFIG_DESC);

    assertFalse(config.buildInstrumentationEnabled());
    assertEquals("file:/tmp/agent.jar", config.agentJarUri());
    assertEquals(new File("/tmp/agent.jar"), config.agentJarFile());
    assertFalse(config.autoConfigurationEnabled());
    assertEquals("-Xmx1g", config.additionalChildProcessJvmArgs());
    assertFalse(config.compilerPluginAutoConfigurationEnabled());
    assertEquals("1.0.0", config.compilerPluginVersion());
    assertEquals("0.8.11", config.jacocoPluginVersion());
    assertTrue(config.jacocoPluginVersionProvided());
    assertEquals(asList("main", "integration"), config.gradleSourceSets());
    assertTrue(config.gradleDependencyVerificationEnabled());
    assertEquals(Integer.valueOf(5005), config.debugPort());
    assertEquals("localhost", config.signalServerHost());
    assertEquals(1234, config.signalServerPort());
    assertEquals(500, config.signalClientTimeoutMillis());
  }

  @TableTest({
    "scenario  | uri      | message                             ",
    "unset     |          | 'Agent JAR URI is not set in config'",
    "empty     | ''       | 'Agent JAR URI is not set in config'",
    "malformed | 'a b:\\' | 'Malformed agent JAR URI: a b:\\'   "
  })
  void rejectsAMissingOrMalformedAgentJarUri(@Nullable String uri, String message) {
    CiVisibilityBuildConfig config =
        TestConfigs.create(CI_VISIBILITY_BUILD_CONFIG_DESC, "DD_CIVISIBILITY_AGENT_JAR_URI", uri);

    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, config::agentJarFile);
    assertEquals(message, e.getMessage());
  }

  @Test
  void readsTheBuildInstrumentationSwitchFromABuildTimeConfig() {
    CiVisibilityBuildConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_BUILD_INSTRUMENTATION_ENABLED", "false")
            .buildTime()
            .build()
            .load(CI_VISIBILITY_BUILD_CONFIG_DESC);

    assertFalse(config.buildInstrumentationEnabled());
    assertRuntimeKeyAtBuildTime(
        "CiVisibilityBuildConfig.autoConfigurationEnabled()",
        "DD_CIVISIBILITY_AUTO_CONFIGURATION_ENABLED",
        config::autoConfigurationEnabled);
    assertRuntimeKeyAtBuildTime(
        "CiVisibilityBuildConfig.configuredJacocoPluginVersion()",
        "DD_CIVISIBILITY_JACOCO_PLUGIN_VERSION",
        config::jacocoPluginVersion);
  }
}
