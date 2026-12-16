package datadog.trace.api.telemetry;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.telemetry.TelemetryConfig.TELEMETRY_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class TelemetryConfigTest {
  @Test
  void readsDeclaredDefaults() {
    TelemetryConfig config = TestConfigs.create(TELEMETRY_CONFIG_DESC);

    assertTrue(config.enabled());
    assertEquals(60f, config.heartbeatInterval());
    assertEquals(86400L, config.extendedHeartbeatInterval());
    assertEquals(10f, config.metricsInterval());
    assertTrue(config.metricsEnabled());
    assertTrue(config.logCollectionEnabled());
    assertTrue(config.dependencyCollectionEnabled());
    assertEquals(100000, config.dependencyResolutionQueueSize());
    assertEquals(1000L, config.dependencyResolutionPeriodMillis());
    assertFalse(config.debugRequestsEnabled());
  }

  @Test
  void readsConfiguredValues() {
    TelemetryConfig config =
        TestConfigs.builder()
            .set("DD_INSTRUMENTATION_TELEMETRY_ENABLED", "false")
            .set("DD_TELEMETRY_HEARTBEAT_INTERVAL", "1.5")
            .set("DD_TELEMETRY_EXTENDED_HEARTBEAT_INTERVAL", "3600")
            .set("DD_TELEMETRY_METRICS_INTERVAL", "2.5")
            .set("DD_TELEMETRY_METRICS_ENABLED", "false")
            .set("DD_TELEMETRY_LOG_COLLECTION_ENABLED", "false")
            .set("DD_TELEMETRY_DEPENDENCY_COLLECTION_ENABLED", "false")
            .set("DD_TELEMETRY_DEPENDENCY_RESOLUTION_QUEUE_SIZE", "42")
            .set("DD_TELEMETRY_DEPENDENCY_RESOLUTION_PERIOD_MILLIS", "250")
            .set("DD_TELEMETRY_DEBUG_REQUESTS_ENABLED", "true")
            .build()
            .load(TELEMETRY_CONFIG_DESC);

    assertFalse(config.enabled());
    assertEquals(1.5f, config.heartbeatInterval());
    assertEquals(3600L, config.extendedHeartbeatInterval());
    assertEquals(2.5f, config.metricsInterval());
    assertFalse(config.metricsEnabled());
    assertFalse(config.logCollectionEnabled());
    assertFalse(config.dependencyCollectionEnabled());
    assertEquals(42, config.dependencyResolutionQueueSize());
    assertEquals(250L, config.dependencyResolutionPeriodMillis());
    assertTrue(config.debugRequestsEnabled());
  }

  @TableTest({
    "scenario    | value   | expected",
    "default     |         | 60.0    ",
    "lower bound | 0.1     | 0.1     ",
    "upper bound | 3600    | 3600.0  ",
    "too low     | 0.05    | 60.0    ",
    "too high    | 3600.5  | 60.0    ",
    "negative    | -1      | 60.0    ",
    "invalid     | invalid | 60.0    "
  })
  void validatesTheHeartbeatInterval(@Nullable String value, float expected) {
    TelemetryConfig config =
        TestConfigs.create(TELEMETRY_CONFIG_DESC, "DD_TELEMETRY_HEARTBEAT_INTERVAL", value);

    assertEquals(expected, config.heartbeatInterval());
  }

  @TableTest({
    "scenario    | value   | expected",
    "default     |         | 10.0    ",
    "lower bound | 0.1     | 0.1     ",
    "upper bound | 3600    | 3600.0  ",
    "too low     | 0       | 10.0    ",
    "too high    | 7200    | 10.0    ",
    "invalid     | invalid | 10.0    "
  })
  void validatesTheMetricsInterval(@Nullable String value, float expected) {
    TelemetryConfig config =
        TestConfigs.create(TELEMETRY_CONFIG_DESC, "DD_TELEMETRY_METRICS_INTERVAL", value);

    assertEquals(expected, config.metricsInterval());
  }

  @TableTest({
    "scenario   | value         | expected",
    "default    |               | true    ",
    "disabled   | false         | false   ",
    "numeric    | 0             | false   ",
    "upper case | FALSE         | false   ",
    "invalid    | not-a-boolean | true    "
  })
  void readsTheDependencyCollectionSwitch(@Nullable String value, boolean expected) {
    TelemetryConfig config =
        TestConfigs.create(
            TELEMETRY_CONFIG_DESC, "DD_TELEMETRY_DEPENDENCY_COLLECTION_ENABLED", value);

    assertEquals(expected, config.dependencyCollectionEnabled());
  }

  @Test
  void holdsTheActivationAsBuildTimeSetting() {
    TelemetryConfig config =
        TestConfigs.builder()
            .set("DD_INSTRUMENTATION_TELEMETRY_ENABLED", "false")
            .buildTime()
            .build()
            .load(TELEMETRY_CONFIG_DESC);

    assertFalse(config.enabled());
    assertRuntimeKeyAtBuildTime(
        "TelemetryConfig.metricsEnabled()", "DD_TELEMETRY_METRICS_ENABLED", config::metricsEnabled);
    assertRuntimeKeyAtBuildTime(
        "TelemetryConfig.configuredHeartbeatInterval()",
        "DD_TELEMETRY_HEARTBEAT_INTERVAL",
        config::heartbeatInterval);
  }
}
