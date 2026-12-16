package datadog.trace.api;

import static datadog.trace.api.config.DebuggerConfig.DEBUGGER_SOURCE_FILE_TRACKING_ENABLED;
import static datadog.trace.api.config.DebuggerConfig.DYNAMIC_INSTRUMENTATION_ENABLED;
import static datadog.trace.api.config.DebuggerConfig.DYNAMIC_INSTRUMENTATION_MAX_PAYLOAD_SIZE;
import static datadog.trace.api.config.DebuggerConfig.DYNAMIC_INSTRUMENTATION_METRICS_ENABLED;
import static datadog.trace.api.config.DebuggerConfig.DYNAMIC_INSTRUMENTATION_SNAPSHOT_URL;
import static datadog.trace.api.config.DebuggerConfig.DYNAMIC_INSTRUMENTATION_UPLOAD_INTERVAL_SECONDS;
import static datadog.trace.api.config.DebuggerConfig.SYMBOL_DATABASE_ENABLED;
import static datadog.trace.api.config.DebuggerConfig.SYMBOL_DATABASE_FLUSH_THRESHOLD;
import static datadog.trace.api.config.GeneralConfig.RUNTIME_METRICS_ENABLED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests that {@link Config} delegates to the Dynamic Instrumentation and Symbol Database groups.
 */
@ExtendWith(WithConfigExtension.class)
class ConfigDynamicInstrumentationTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = DYNAMIC_INSTRUMENTATION_ENABLED, value = "true")
  @WithConfig(key = DYNAMIC_INSTRUMENTATION_UPLOAD_INTERVAL_SECONDS, value = "0.5")
  @WithConfig(key = DYNAMIC_INSTRUMENTATION_MAX_PAYLOAD_SIZE, value = "2")
  @WithConfig(key = DEBUGGER_SOURCE_FILE_TRACKING_ENABLED, value = "false")
  @WithConfig(key = SYMBOL_DATABASE_ENABLED, value = "false")
  @WithConfig(key = SYMBOL_DATABASE_FLUSH_THRESHOLD, value = "10")
  void readsSettingsFromTheGroups() {
    Config config = Config.get();

    assertTrue(config.isDynamicInstrumentationEnabled());
    assertEquals(500, config.getDynamicInstrumentationUploadFlushInterval());
    assertEquals(2048L, config.getDynamicInstrumentationMaxPayloadSize());
    assertFalse(config.isDebuggerSourceFileTrackingEnabled());
    assertEquals("", config.getDynamicInstrumentationRedactedIdentifiers());
    assertFalse(config.isSymbolDatabaseEnabled());
    assertEquals(10, config.getSymbolDatabaseFlushThreshold());
  }

  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = RUNTIME_METRICS_ENABLED, value = "false")
  @WithConfig(key = DYNAMIC_INSTRUMENTATION_METRICS_ENABLED, value = "true")
  void disablesTheProbeMetricsWithTheRuntimeMetrics() {
    Config config = Config.get();

    assertFalse(config.isDynamicInstrumentationMetricsEnabled());
    assertTrue(config.getDynamicInstrumentationConfig().metricsEnabled());
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(DYNAMIC_INSTRUMENTATION_ENABLED, "true");
    properties.setProperty(DYNAMIC_INSTRUMENTATION_SNAPSHOT_URL, "http://localhost:1234/snapshots");
    properties.setProperty(SYMBOL_DATABASE_ENABLED, "false");

    Config config = Config.get(properties);

    assertTrue(config.getDynamicInstrumentationConfig().enabled());
    assertEquals("http://localhost:1234/snapshots", config.getFinalDebuggerSnapshotUrl());
    assertFalse(config.getSymbolDatabaseConfig().enabled());
    assertFalse(Config.get().getDynamicInstrumentationConfig().enabled());
  }
}
