package datadog.trace.api.civisibility;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.civisibility.CiVisibilityConfig.CI_VISIBILITY_CONFIG_DESC;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class CiVisibilityConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    CiVisibilityConfig config = TestConfigs.create(CI_VISIBILITY_CONFIG_DESC);

    assertFalse(config.enabled());
    assertFalse(config.scalatestForkMonitorEnabled());
    assertTrue(config.traceSanitationEnabled());
    assertFalse(config.agentlessEnabled());
    assertNull(config.agentlessUrl());
    assertNull(config.intakeAgentlessUrl());
    assertTrue(config.sourceDataEnabled());
    assertTrue(config.ciProviderIntegrationEnabled());
    assertTrue(config.repoIndexDuplicateKeyCheckEnabled());
    assertFalse(config.repoIndexFollowSymlinks());
    assertEquals(
        asList("/resources/", "/java/", "/groovy/", "/kotlin/", "/scala/"),
        config.resourceFolderNames());
    assertEquals(30_000L, config.backendApiTimeoutMillis());
    assertEquals(16, config.executionSettingsCacheSize());
    assertEquals(8, config.jvmInfoCacheSize());
    assertNull(config.injectedTracerVersion());
    assertNull(config.sessionName());
    assertNull(config.moduleName());
    assertNull(config.testCommand());
    assertTrue(config.telemetryEnabled());
    assertEquals(500L, config.rumFlushWaitMillis());
    assertFalse(config.autoInjected());
    assertNull(config.manifestFile());
    assertFalse(config.payloadsInFiles());
    assertEquals(emptyMap(), config.runtimeTags());
  }

  @Test
  void reportsTheDeclaredDefaults() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    TestConfigs.builder().reporter(reporter).build().load(CI_VISIBILITY_CONFIG_DESC);

    assertEquals(
        asList(
            "DD_CIVISIBILITY_ENABLED 1 DEFAULT false",
            "DD_CIVISIBILITY_SCALATEST_FORK_MONITOR_ENABLED 1 DEFAULT false",
            "DD_CIVISIBILITY_TRACE_SANITATION_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_AGENTLESS_ENABLED 1 DEFAULT false",
            "DD_CIVISIBILITY_AGENTLESS_URL 1 DEFAULT null",
            "DD_CIVISIBILITY_INTAKE_AGENTLESS_URL 1 DEFAULT null",
            "DD_CIVISIBILITY_SOURCE_DATA_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_CIPROVIDER_INTEGRATION_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_REPO_INDEX_DUPLICATE_KEY_CHECK_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_REPO_INDEX_FOLLOW_SYMLINKS 1 DEFAULT false",
            "DD_CIVISIBILITY_RESOURCE_FOLDER_NAMES 1 DEFAULT [/resources/, /java/, /groovy/, /kotlin/, /scala/]",
            "DD_CIVISIBILITY_BACKEND_API_TIMEOUT_MILLIS 1 DEFAULT 30000",
            "DD_CIVISIBILITY_EXECUTION_SETTINGS_CACHE_SIZE 1 DEFAULT 16",
            "DD_CIVISIBILITY_JVM_INFO_CACHE_SIZE 1 DEFAULT 8",
            "DD_CIVISIBILITY_INJECTED_TRACER_VERSION 1 DEFAULT null",
            "DD_TEST_SESSION_NAME 1 DEFAULT null",
            "DD_CIVISIBILITY_MODULE_NAME 1 DEFAULT null",
            "DD_CIVISIBILITY_TEST_COMMAND 1 DEFAULT null",
            "DD_CIVISIBILITY_TELEMETRY_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_RUM_FLUSH_WAIT_MILLIS 1 DEFAULT 500",
            "DD_CIVISIBILITY_AUTO_INSTRUMENTATION_PROVIDER 1 DEFAULT null",
            "DD_TEST_OPTIMIZATION_MANIFEST_FILE 1 DEFAULT null",
            "DD_TEST_OPTIMIZATION_PAYLOADS_IN_FILES 1 DEFAULT false",
            "DD_TEST_OPTIMIZATION_RUNTIME_TAGS 1 DEFAULT null"),
        reporter.reports());
  }

  @Test
  void readsConfiguredValues() {
    CiVisibilityConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_ENABLED", "true")
            .set("DD_CIVISIBILITY_SCALATEST_FORK_MONITOR_ENABLED", "true")
            .set("DD_CIVISIBILITY_TRACE_SANITATION_ENABLED", "false")
            .set("DD_CIVISIBILITY_AGENTLESS_ENABLED", "true")
            .set("DD_CIVISIBILITY_AGENTLESS_URL", "https://agentless.example.com")
            .set("DD_CIVISIBILITY_INTAKE_AGENTLESS_URL", "https://intake.example.com")
            .set("DD_CIVISIBILITY_SOURCE_DATA_ENABLED", "false")
            .set("DD_CIVISIBILITY_CIPROVIDER_INTEGRATION_ENABLED", "false")
            .set("DD_CIVISIBILITY_REPO_INDEX_DUPLICATE_KEY_CHECK_ENABLED", "false")
            .set("DD_CIVISIBILITY_REPO_INDEX_FOLLOW_SYMLINKS", "true")
            .set("DD_CIVISIBILITY_RESOURCE_FOLDER_NAMES", "/res/, /src/")
            .set("DD_CIVISIBILITY_BACKEND_API_TIMEOUT_MILLIS", "1234")
            .set("DD_CIVISIBILITY_EXECUTION_SETTINGS_CACHE_SIZE", "3")
            .set("DD_CIVISIBILITY_JVM_INFO_CACHE_SIZE", "4")
            .set("DD_CIVISIBILITY_INJECTED_TRACER_VERSION", "1.2.3")
            .set("DD_TEST_SESSION_NAME", "session")
            .set("DD_CIVISIBILITY_MODULE_NAME", "module")
            .set("DD_CIVISIBILITY_TEST_COMMAND", "mvn test")
            .set("DD_CIVISIBILITY_TELEMETRY_ENABLED", "false")
            .set("DD_CIVISIBILITY_RUM_FLUSH_WAIT_MILLIS", "42")
            .set("DD_CIVISIBILITY_AUTO_INSTRUMENTATION_PROVIDER", "provider")
            .set("DD_TEST_OPTIMIZATION_MANIFEST_FILE", "manifest.txt")
            .set("DD_TEST_OPTIMIZATION_PAYLOADS_IN_FILES", "true")
            .set("DD_TEST_OPTIMIZATION_RUNTIME_TAGS", "{\"os.version\":\"6.12.0\"}")
            .build()
            .load(CI_VISIBILITY_CONFIG_DESC);

    assertTrue(config.enabled());
    assertTrue(config.scalatestForkMonitorEnabled());
    assertFalse(config.traceSanitationEnabled());
    assertTrue(config.agentlessEnabled());
    assertEquals("https://agentless.example.com", config.agentlessUrl());
    assertEquals("https://intake.example.com", config.intakeAgentlessUrl());
    assertFalse(config.sourceDataEnabled());
    assertFalse(config.ciProviderIntegrationEnabled());
    assertFalse(config.repoIndexDuplicateKeyCheckEnabled());
    assertTrue(config.repoIndexFollowSymlinks());
    assertEquals(asList("/res/", "/src/"), config.resourceFolderNames());
    assertEquals(1234L, config.backendApiTimeoutMillis());
    assertEquals(3, config.executionSettingsCacheSize());
    assertEquals(4, config.jvmInfoCacheSize());
    assertEquals("1.2.3", config.injectedTracerVersion());
    assertEquals("session", config.sessionName());
    assertEquals("module", config.moduleName());
    assertEquals("mvn test", config.testCommand());
    assertFalse(config.telemetryEnabled());
    assertEquals(42L, config.rumFlushWaitMillis());
    assertTrue(config.autoInjected());
    assertEquals("manifest.txt", config.manifestFile());
    assertTrue(config.payloadsInFiles());
    assertEquals(singletonMap("os.version", "6.12.0"), config.runtimeTags());
  }

  @TableTest({
    "scenario | url                  | expected            ",
    "unset    |                      |                     ",
    "empty    | ''                   |                     ",
    "invalid  | 'not a url'          |                     ",
    "valid    | 'http://example.com' | 'http://example.com'"
  })
  void dropsTheInvalidAgentlessUrls(@Nullable String url, @Nullable String expected) {
    CiVisibilityConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_AGENTLESS_URL", url)
            .set("DD_CIVISIBILITY_INTAKE_AGENTLESS_URL", url)
            .build()
            .load(CI_VISIBILITY_CONFIG_DESC);

    assertEquals(expected, config.agentlessUrl());
    assertEquals(expected, config.intakeAgentlessUrl());
  }

  @TableTest({
    "scenario | provider | expected",
    "unset    |          | false   ",
    "blank    | ' '      | false   ",
    "set      | provider | true    "
  })
  void tellsWhetherTheTracerIsAutoInjected(@Nullable String provider, boolean expected) {
    CiVisibilityConfig config =
        TestConfigs.create(
            CI_VISIBILITY_CONFIG_DESC, "DD_CIVISIBILITY_AUTO_INSTRUMENTATION_PROVIDER", provider);

    assertEquals(expected, config.autoInjected());
  }

  @Test
  void readsTheBuildTimeSwitchesFromABuildTimeConfig() {
    CiVisibilityConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_ENABLED", "true")
            .set("DD_CIVISIBILITY_SCALATEST_FORK_MONITOR_ENABLED", "true")
            .buildTime()
            .build()
            .load(CI_VISIBILITY_CONFIG_DESC);

    assertTrue(config.enabled());
    assertTrue(config.scalatestForkMonitorEnabled());
    assertRuntimeKeyAtBuildTime(
        "CiVisibilityConfig.agentlessEnabled()",
        "DD_CIVISIBILITY_AGENTLESS_ENABLED",
        config::agentlessEnabled);
    assertRuntimeKeyAtBuildTime(
        "CiVisibilityConfig.configuredRuntimeTags()",
        "DD_TEST_OPTIMIZATION_RUNTIME_TAGS",
        config::runtimeTags);
  }
}
