package datadog.trace.api;

import static datadog.trace.api.config.OtlpConfig.Compression.GZIP;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_BATCH_SIZE;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_ENABLED;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_EXPORTER;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_INTERVAL;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_QUEUE_SIZE;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_TIMEOUT;
import static datadog.trace.api.config.OtlpConfig.METRICS_OTEL_CARDINALITY_LIMIT;
import static datadog.trace.api.config.OtlpConfig.METRICS_OTEL_ENABLED;
import static datadog.trace.api.config.OtlpConfig.METRICS_OTEL_EXPERIMENTAL_ENABLED;
import static datadog.trace.api.config.OtlpConfig.METRICS_OTEL_EXPORTER;
import static datadog.trace.api.config.OtlpConfig.OTLP_LOGS_COMPRESSION;
import static datadog.trace.api.config.OtlpConfig.OTLP_LOGS_PROTOCOL;
import static datadog.trace.api.config.OtlpConfig.OTLP_LOGS_TIMEOUT;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_ENDPOINT;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_PROTOCOL;
import static datadog.trace.api.config.OtlpConfig.OTLP_TRACES_COMPRESSION;
import static datadog.trace.api.config.OtlpConfig.OTLP_TRACES_PROTOCOL;
import static datadog.trace.api.config.OtlpConfig.OTLP_TRACES_TIMEOUT;
import static datadog.trace.api.config.OtlpConfig.Protocol.GRPC;
import static datadog.trace.api.config.OtlpConfig.Protocol.HTTP_JSON;
import static datadog.trace.api.config.OtlpConfig.Protocol.HTTP_PROTOBUF;
import static datadog.trace.api.config.OtlpConfig.TRACE_OTEL_ENABLED;
import static datadog.trace.api.config.OtlpConfig.TRACE_OTEL_EXPORTER;
import static datadog.trace.api.config.OtlpConfig.TRACE_OTEL_SDK_SELF_MONITORING_METRICS_ENABLED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} and {@link InstrumenterConfig} delegate to the OTLP config groups. */
@ExtendWith(WithConfigExtension.class)
class ConfigOtlpTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = LOGS_OTEL_ENABLED, value = "true")
  @WithConfig(key = LOGS_OTEL_EXPORTER, value = "otlp")
  @WithConfig(key = LOGS_OTEL_INTERVAL, value = "500")
  @WithConfig(key = LOGS_OTEL_TIMEOUT, value = "20000")
  @WithConfig(key = LOGS_OTEL_QUEUE_SIZE, value = "100")
  @WithConfig(key = LOGS_OTEL_BATCH_SIZE, value = "10")
  @WithConfig(key = OTLP_LOGS_PROTOCOL, value = "grpc")
  @WithConfig(key = OTLP_LOGS_COMPRESSION, value = "gzip")
  @WithConfig(key = OTLP_LOGS_TIMEOUT, value = "5000")
  void readsTheLogsSettingsFromTheGroup() {
    Config config = Config.get();

    assertTrue(config.isLogsOtelEnabled());
    assertTrue(config.isLogsOtlpExporterEnabled());
    assertTrue(config.isOtlpLogsExportEnabled());
    assertEquals(500, config.getLogsOtelInterval());
    assertEquals(20000, config.getLogsOtelTimeout());
    assertEquals(100, config.getLogsOtelQueueSize());
    assertEquals(10, config.getLogsOtelBatchSize());
    assertEquals(GRPC, config.getOtlpLogsProtocol());
    assertEquals(GZIP, config.getOtlpLogsCompression());
    assertEquals(5000, config.getOtlpLogsTimeout());
    assertEquals("http://localhost:4317", config.getOtlpLogsEndpoint());
  }

  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = METRICS_OTEL_ENABLED, value = "true")
  @WithConfig(key = METRICS_OTEL_EXPORTER, value = "otlp")
  @WithConfig(key = METRICS_OTEL_CARDINALITY_LIMIT, value = "100")
  @WithConfig(key = METRICS_OTEL_EXPERIMENTAL_ENABLED, value = "true")
  @WithConfig(key = TRACE_OTEL_SDK_SELF_MONITORING_METRICS_ENABLED, value = "true")
  @WithConfig(key = OTLP_METRICS_PROTOCOL, value = "http/json")
  void readsTheMetricsSettingsFromTheGroup() {
    Config config = Config.get();

    assertTrue(config.isMetricsOtelEnabled());
    assertTrue(config.isMetricsOtlpExporterEnabled());
    assertTrue(config.isOtlpMetricsExportEnabled());
    assertTrue(config.isMetricsOtelExperimentalEnabled());
    assertTrue(config.isTraceOtelSdkSelfMonitoringMetricsEnabled());
    assertTrue(config.isOtelSdkSelfMonitoringMetricsActive());
    assertEquals(100, config.getMetricsOtelCardinalityLimit());
    assertEquals(HTTP_JSON, config.getOtlpMetricsProtocol());
    assertEquals("http://localhost:4318/v1/metrics", config.getOtlpMetricsEndpoint());
  }

  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = TRACE_OTEL_ENABLED, value = "true")
  @WithConfig(key = TRACE_OTEL_EXPORTER, value = "otlp")
  @WithConfig(key = OTLP_TRACES_PROTOCOL, value = "grpc")
  @WithConfig(key = OTLP_TRACES_COMPRESSION, value = "gzip")
  @WithConfig(key = OTLP_TRACES_TIMEOUT, value = "5000")
  void readsTheTracesSettingsFromTheGroup() {
    Config config = Config.get();

    assertTrue(config.isTraceOtelEnabled());
    assertTrue(config.isTraceOtlpExporterEnabled());
    assertEquals(GRPC, config.getOtlpTracesProtocol());
    assertEquals(GZIP, config.getOtlpTracesCompression());
    assertEquals(5000, config.getOtlpTracesTimeout());
    assertEquals("http://localhost:4317", config.getOtlpTracesEndpoint());
  }

  @Test
  @WithConfig(key = "OTEL_SDK_DISABLED", value = "true", env = true, addPrefix = false)
  @WithConfig(key = TRACE_OTEL_ENABLED, value = "true")
  @WithConfig(key = METRICS_OTEL_ENABLED, value = "true")
  @WithConfig(key = LOGS_OTEL_ENABLED, value = "true")
  void appliesTheOpenTelemetrySdkSwitchToTheActivations() {
    Config config = Config.get();

    assertTrue(config.getOtlpTracesConfig().configuredEnabled());
    assertFalse(config.isTraceOtelEnabled());
    assertTrue(config.getOtlpMetricsConfig().configuredEnabled());
    assertFalse(config.isMetricsOtelEnabled());
    assertTrue(config.getOtlpLogsConfig().configuredEnabled());
    assertFalse(config.isLogsOtelEnabled());
  }

  @Test
  @WithConfig(key = LOGS_OTEL_ENABLED, value = "true")
  @WithConfig(
      key = "OTEL_EXPORTER_OTLP_LOGS_PROTOCOL",
      value = "grpc",
      env = true,
      addPrefix = false)
  void readsTheMappedOpenTelemetrySettings() {
    Config config = Config.get();

    assertTrue(config.getOtlpLogsConfig().otlpExporterEnabled());
    assertEquals(GRPC, config.getOtlpLogsConfig().protocol());
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(OTLP_LOGS_PROTOCOL, "grpc");
    properties.setProperty(OTLP_METRICS_ENDPOINT, "http://collector:4318/v1/metrics");
    properties.setProperty(OTLP_TRACES_TIMEOUT, "5000");

    Config config = Config.get(properties);

    assertEquals(GRPC, config.getOtlpLogsConfig().protocol());
    assertEquals("http://collector:4318/v1/metrics", config.getOtlpMetricsEndpoint());
    assertEquals(5000, config.getOtlpTracesConfig().otlpTimeout());
    assertEquals(HTTP_PROTOBUF, Config.get().getOtlpLogsConfig().protocol());
    assertEquals(10000, Config.get().getOtlpTracesConfig().otlpTimeout());
  }
}
