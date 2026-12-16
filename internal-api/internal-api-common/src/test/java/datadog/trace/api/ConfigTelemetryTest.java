package datadog.trace.api;

import static datadog.trace.api.config.GeneralConfig.TELEMETRY_DEBUG_REQUESTS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TELEMETRY_DEPENDENCY_COLLECTION_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TELEMETRY_DEPENDENCY_RESOLUTION_PERIOD_MILLIS;
import static datadog.trace.api.config.GeneralConfig.TELEMETRY_DEPENDENCY_RESOLUTION_QUEUE_SIZE;
import static datadog.trace.api.config.GeneralConfig.TELEMETRY_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TELEMETRY_EXTENDED_HEARTBEAT_INTERVAL;
import static datadog.trace.api.config.GeneralConfig.TELEMETRY_HEARTBEAT_INTERVAL;
import static datadog.trace.api.config.GeneralConfig.TELEMETRY_LOG_COLLECTION_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TELEMETRY_METRICS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TELEMETRY_METRICS_INTERVAL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} and {@link InstrumenterConfig} read the telemetry config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigTelemetryTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = TELEMETRY_HEARTBEAT_INTERVAL, value = "1.5")
  @WithConfig(key = TELEMETRY_EXTENDED_HEARTBEAT_INTERVAL, value = "3600")
  @WithConfig(key = TELEMETRY_METRICS_INTERVAL, value = "2.5")
  @WithConfig(key = TELEMETRY_METRICS_ENABLED, value = "false")
  @WithConfig(key = TELEMETRY_DEPENDENCY_COLLECTION_ENABLED, value = "false")
  @WithConfig(key = TELEMETRY_DEPENDENCY_RESOLUTION_QUEUE_SIZE, value = "42")
  @WithConfig(key = TELEMETRY_DEPENDENCY_RESOLUTION_PERIOD_MILLIS, value = "250")
  @WithConfig(key = TELEMETRY_DEBUG_REQUESTS_ENABLED, value = "true")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertEquals(1.5f, config.getTelemetryHeartbeatInterval());
    assertEquals(3600L, config.getTelemetryExtendedHeartbeatInterval());
    assertEquals(2.5f, config.getTelemetryMetricsInterval());
    assertFalse(config.isTelemetryMetricsEnabled());
    assertFalse(config.isTelemetryDependencyServiceEnabled());
    assertEquals(42, config.getTelemetryDependencyResolutionQueueSize());
    assertEquals(250L, config.getDependecyResolutionPeriodMillis());
    assertTrue(config.isTelemetryDebugRequestsEnabled());
  }

  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = TELEMETRY_HEARTBEAT_INTERVAL, value = "0.01")
  @WithConfig(key = TELEMETRY_METRICS_INTERVAL, value = "4000")
  void fallsBackToTheDefaultIntervalsWhenOutOfRange() {
    Config config = Config.get();

    assertEquals(60f, config.getTelemetryHeartbeatInterval());
    assertEquals(10f, config.getTelemetryMetricsInterval());
  }

  @Test
  void enablesTheLogCollectionByDefault() {
    assertTrue(InstrumenterConfig.get().isTelemetryEnabled());
    assertTrue(Config.get().isTelemetryLogCollectionEnabled());
  }

  @Test
  @WithConfig(key = TELEMETRY_LOG_COLLECTION_ENABLED, value = "false")
  void disablesTheLogCollection() {
    assertTrue(Config.get().getTelemetryConfig().enabled());
    assertFalse(Config.get().isTelemetryLogCollectionEnabled());
  }

  @Test
  @WithConfig(key = TELEMETRY_ENABLED, value = "false")
  void disablesTheLogCollectionWithTelemetry() {
    assertFalse(InstrumenterConfig.get().isTelemetryEnabled());
    assertFalse(Config.get().isTelemetryEnabled());
    assertTrue(Config.get().getTelemetryConfig().logCollectionEnabled());
    assertFalse(Config.get().isTelemetryLogCollectionEnabled());
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(TELEMETRY_HEARTBEAT_INTERVAL, "5");
    properties.setProperty(TELEMETRY_DEBUG_REQUESTS_ENABLED, "true");

    Config config = Config.get(properties);

    assertEquals(5f, config.getTelemetryConfig().heartbeatInterval());
    assertTrue(config.getTelemetryConfig().debugRequestsEnabled());
    assertEquals(60f, Config.get().getTelemetryConfig().heartbeatInterval());
    assertFalse(Config.get().getTelemetryConfig().debugRequestsEnabled());
  }
}
