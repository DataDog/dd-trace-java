package datadog.trace.api.featureflag;

import static datadog.trace.api.featureflag.FeatureFlaggingConfig.FEATURE_FLAGGING_CONFIG_DESC;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.ConfigLifecycleException;
import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import datadog.trace.api.FeatureFlaggingSource;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class FeatureFlaggingConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    FeatureFlaggingConfig config = TestConfigs.create(FEATURE_FLAGGING_CONFIG_DESC);

    assertTrue(config.enabled());
    assertEquals("agentless", config.configuredConfigurationSource());
    assertEquals(FeatureFlaggingSource.AGENTLESS, config.configurationSource());
    assertNull(config.agentlessBaseUrl());
    assertEquals(30, config.agentlessPollIntervalSeconds());
    assertEquals(5, config.agentlessRequestTimeoutSeconds());
    assertTrue(config.exposuresDatadogLoggingEnabled());
    assertFalse(config.evaluationTelemetryPerSubjectOptOutEnabled());
    assertEquals("disabled", config.experimentationOptOutMode());
    assertFalse(config.spanEnrichmentEnabled());
    assertTrue(config.evaluationCountsEnabled());
  }

  @Test
  void reportsTheDeclaredDefaults() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    TestConfigs.builder().reporter(reporter).build().load(FEATURE_FLAGGING_CONFIG_DESC);

    assertEquals(
        asList(
            "DD_FEATURE_FLAGS_ENABLED 1 DEFAULT true",
            "DD_FEATURE_FLAGS_CONFIGURATION_SOURCE 1 DEFAULT agentless",
            "DD_FEATURE_FLAGS_CONFIGURATION_SOURCE_AGENTLESS_BASE_URL 1 DEFAULT null",
            "DD_FEATURE_FLAGS_CONFIGURATION_SOURCE_AGENTLESS_POLL_INTERVAL_SECONDS 1 DEFAULT 30",
            "DD_FEATURE_FLAGS_CONFIGURATION_SOURCE_AGENTLESS_REQUEST_TIMEOUT_SECONDS 1 DEFAULT 5",
            "DD_FEATURE_FLAGS_EXPOSURES_DATADOG_LOGGING_ENABLED 1 DEFAULT true",
            "DD_FEATURE_FLAGS_EVALUATION_TELEMETRY_PER_SUBJECT_OPT_OUT_ENABLED 1 DEFAULT false",
            "DD_FEATURE_FLAGS_EXPERIMENTATION_OPT_OUT_MODE 1 DEFAULT disabled",
            "DD_EXPERIMENTAL_FLAGGING_PROVIDER_SPAN_ENRICHMENT_ENABLED 1 DEFAULT false",
            "DD_FLAGGING_EVALUATION_COUNTS_ENABLED 1 DEFAULT true"),
        reporter.reports());
  }

  @Test
  void readsConfiguredValues() {
    FeatureFlaggingConfig config =
        TestConfigs.builder()
            .set("DD_FEATURE_FLAGS_ENABLED", "false")
            .set("DD_FEATURE_FLAGS_CONFIGURATION_SOURCE", "remote_config")
            .set("DD_FEATURE_FLAGS_CONFIGURATION_SOURCE_AGENTLESS_BASE_URL", "https://cdn.example")
            .set("DD_FEATURE_FLAGS_CONFIGURATION_SOURCE_AGENTLESS_POLL_INTERVAL_SECONDS", "60")
            .set("DD_FEATURE_FLAGS_CONFIGURATION_SOURCE_AGENTLESS_REQUEST_TIMEOUT_SECONDS", "2")
            .set("DD_FEATURE_FLAGS_EXPOSURES_DATADOG_LOGGING_ENABLED", "false")
            .set("DD_FEATURE_FLAGS_EVALUATION_TELEMETRY_PER_SUBJECT_OPT_OUT_ENABLED", "true")
            .set("DD_FEATURE_FLAGS_EXPERIMENTATION_OPT_OUT_MODE", "immediate")
            .set("DD_EXPERIMENTAL_FLAGGING_PROVIDER_SPAN_ENRICHMENT_ENABLED", "true")
            .set("DD_FLAGGING_EVALUATION_COUNTS_ENABLED", "false")
            .build()
            .load(FEATURE_FLAGGING_CONFIG_DESC);

    assertFalse(config.enabled());
    assertEquals("remote_config", config.configuredConfigurationSource());
    assertEquals(FeatureFlaggingSource.REMOTE_CONFIG, config.configurationSource());
    assertEquals("https://cdn.example", config.agentlessBaseUrl());
    assertEquals(60, config.agentlessPollIntervalSeconds());
    assertEquals(2, config.agentlessRequestTimeoutSeconds());
    assertFalse(config.exposuresDatadogLoggingEnabled());
    assertTrue(config.evaluationTelemetryPerSubjectOptOutEnabled());
    assertEquals("immediate", config.experimentationOptOutMode());
    assertTrue(config.spanEnrichmentEnabled());
    assertFalse(config.evaluationCountsEnabled());
  }

  @TableTest({
    "scenario             | value         | expected     ",
    "unset                |               | AGENTLESS    ",
    "empty                | ''            | AGENTLESS    ",
    "blank                | '   '         | AGENTLESS    ",
    "agentless            | agentless     | AGENTLESS    ",
    "case insensitive     | Remote_Config | REMOTE_CONFIG",
    "padded               | ' agentless ' | INVALID      ",
    "unknown              | offline       | INVALID      ",
    "unset is not a value | unset         | INVALID      ",
    "invalid is a source  | invalid       | INVALID      "
  })
  void parsesTheConfigurationSource(@Nullable String value, FeatureFlaggingSource expected) {
    FeatureFlaggingConfig config =
        TestConfigs.create(
            FEATURE_FLAGGING_CONFIG_DESC, "DD_FEATURE_FLAGS_CONFIGURATION_SOURCE", value);

    assertEquals(expected, config.configurationSource());
  }

  @TableTest({
    "scenario           | value | expected",
    "true               | true  | true    ",
    "number             | 0     | false   ",
    "invalid is skipped | maybe | true    ",
    "padded is skipped  | ' 1 ' | true    "
  })
  void readsTheProductSwitch(String value, boolean expected) {
    FeatureFlaggingConfig config =
        TestConfigs.create(FEATURE_FLAGGING_CONFIG_DESC, "DD_FEATURE_FLAGS_ENABLED", value);

    assertEquals(expected, config.enabled());
  }

  @Test
  void readsTheActivationFromABuildTimeConfig() {
    FeatureFlaggingConfig config =
        TestConfigs.builder()
            .set("DD_FEATURE_FLAGS_ENABLED", "false")
            .set("DD_FEATURE_FLAGS_CONFIGURATION_SOURCE", "remote_config")
            .buildTime()
            .build()
            .load(FEATURE_FLAGGING_CONFIG_DESC);

    assertFalse(config.enabled());
    assertEquals("remote_config", config.configuredConfigurationSource());
    assertEquals(FeatureFlaggingSource.REMOTE_CONFIG, config.configurationSource());
  }

  @Test
  void refusesRuntimeKeysInABuildTimeConfig() {
    FeatureFlaggingConfig config =
        TestConfigs.builder().buildTime().build().load(FEATURE_FLAGGING_CONFIG_DESC);

    assertThrows(ConfigLifecycleException.class, config::agentlessBaseUrl);
    assertThrows(ConfigLifecycleException.class, config::agentlessPollIntervalSeconds);
    assertThrows(ConfigLifecycleException.class, config::agentlessRequestTimeoutSeconds);
    assertThrows(ConfigLifecycleException.class, config::exposuresDatadogLoggingEnabled);
    assertThrows(
        ConfigLifecycleException.class, config::evaluationTelemetryPerSubjectOptOutEnabled);
    assertThrows(ConfigLifecycleException.class, config::experimentationOptOutMode);
    assertThrows(ConfigLifecycleException.class, config::spanEnrichmentEnabled);
    assertThrows(ConfigLifecycleException.class, config::evaluationCountsEnabled);
  }
}
