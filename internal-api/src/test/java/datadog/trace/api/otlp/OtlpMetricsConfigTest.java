package datadog.trace.api.otlp;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.config.OtlpConfig.Compression.GZIP;
import static datadog.trace.api.config.OtlpConfig.Compression.NONE;
import static datadog.trace.api.config.OtlpConfig.Protocol.HTTP_JSON;
import static datadog.trace.api.config.OtlpConfig.Protocol.HTTP_PROTOBUF;
import static datadog.trace.api.config.OtlpConfig.Temporality.CUMULATIVE;
import static datadog.trace.api.config.OtlpConfig.Temporality.DELTA;
import static datadog.trace.api.otlp.OtlpMetricsConfig.OTLP_METRICS_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class OtlpMetricsConfigTest {
  @Test
  void readsTheDefaults() {
    OtlpMetricsConfig config = TestConfigs.create(OTLP_METRICS_CONFIG_DESC);

    assertFalse(config.configuredEnabled());
    assertNull(config.exporter());
    assertFalse(config.otlpExporterEnabled());
    assertEquals(10000, config.interval());
    assertEquals(7500, config.timeout());
    assertEquals(2000, config.cardinalityLimit());
    assertTrue(config.experimentalEnabled());
    assertFalse(config.sdkSelfMonitoringEnabled());
    assertNull(config.configuredEndpoint());
    assertEquals(HTTP_PROTOBUF, config.protocol());
    assertEquals(NONE, config.compression());
    assertEquals(7500, config.otlpTimeout());
    assertEquals(DELTA, config.temporalityPreference());
  }

  @Test
  void readsConfiguredValues() {
    OtlpMetricsConfig config =
        TestConfigs.builder()
            .set("DD_METRICS_OTEL_ENABLED", "true")
            .set("DD_METRICS_OTEL_EXPORTER", "otlp")
            .set("DD_METRICS_OTEL_INTERVAL", "5000")
            .set("DD_METRICS_OTEL_TIMEOUT", "6000")
            .set("DD_METRICS_OTEL_CARDINALITY_LIMIT", "100")
            .set("DD_METRICS_OTEL_EXPERIMENTAL_ENABLED", "false")
            .set("DD_TRACE_OTEL_SDK_SELF_MONITORING_METRICS_ENABLED", "true")
            .set("DD_OTLP_METRICS_ENDPOINT", "http://collector:4318/v1/metrics")
            .set("DD_OTLP_METRICS_PROTOCOL", "http/json")
            .set("DD_OTLP_METRICS_COMPRESSION", "GZIP")
            .set("DD_OTLP_METRICS_TIMEOUT", "4000")
            .set("DD_OTLP_METRICS_TEMPORALITY_PREFERENCE", "cumulative")
            .build()
            .load(OTLP_METRICS_CONFIG_DESC);

    assertTrue(config.configuredEnabled());
    assertTrue(config.otlpExporterEnabled());
    assertEquals(5000, config.interval());
    assertEquals(6000, config.timeout());
    assertEquals(100, config.cardinalityLimit());
    assertFalse(config.experimentalEnabled());
    assertTrue(config.sdkSelfMonitoringEnabled());
    assertEquals("http://collector:4318/v1/metrics", config.configuredEndpoint());
    assertEquals(HTTP_JSON, config.protocol());
    assertEquals(GZIP, config.compression());
    assertEquals(4000, config.otlpTimeout());
    assertEquals(CUMULATIVE, config.temporalityPreference());
  }

  @TableTest({
    "scenario                   | key                               | value | interval | timeout | cardinalityLimit",
    "negative interval          | DD_METRICS_OTEL_INTERVAL          | -1    | 10000    | 7500    | 2000            ",
    "negative timeout           | DD_METRICS_OTEL_TIMEOUT           | -1    | 10000    | 7500    | 2000            ",
    "negative cardinality limit | DD_METRICS_OTEL_CARDINALITY_LIMIT | -1    | 10000    | 7500    | 2000            ",
    "zero cardinality limit     | DD_METRICS_OTEL_CARDINALITY_LIMIT | 0     | 10000    | 7500    | 0               "
  })
  void replacesInvalidValuesByTheDefault(
      String key, String value, int interval, int timeout, int cardinalityLimit) {
    OtlpMetricsConfig config = TestConfigs.create(OTLP_METRICS_CONFIG_DESC, key, value);

    assertEquals(interval, config.interval());
    assertEquals(timeout, config.timeout());
    assertEquals(cardinalityLimit, config.cardinalityLimit());
  }

  @TableTest({
    "scenario                     | exportTimeout | otlpTimeout | expected",
    "default                      |               |             | 7500    ",
    "shorter export timeout       | 5000          |             | 5000    ",
    "longer export timeout capped | 9000          |             | 7500    ",
    "configured                   | 5000          | 9000        | 9000    ",
    "negative                     | 5000          | -34         | 5000    "
  })
  void defaultsTheOtlpTimeoutToTheExportTimeout(
      String exportTimeout, String otlpTimeout, int expected) {
    OtlpMetricsConfig config =
        TestConfigs.builder()
            .set("DD_METRICS_OTEL_TIMEOUT", exportTimeout)
            .set("DD_OTLP_METRICS_TIMEOUT", otlpTimeout)
            .build()
            .load(OTLP_METRICS_CONFIG_DESC);

    assertEquals(expected, config.otlpTimeout());
  }

  @Test
  void holdsTheActivationAsBuildTimeSetting() {
    OtlpMetricsConfig config =
        TestConfigs.builder()
            .set("DD_METRICS_OTEL_ENABLED", "true")
            .buildTime()
            .build()
            .load(OTLP_METRICS_CONFIG_DESC);

    assertTrue(config.configuredEnabled());
    assertRuntimeKeyAtBuildTime(
        "OtlpMetricsConfig.exporter()", "DD_METRICS_OTEL_EXPORTER", config::exporter);
    assertRuntimeKeyAtBuildTime(
        "OtlpMetricsConfig.temporalityPreference()",
        "DD_OTLP_METRICS_TEMPORALITY_PREFERENCE",
        config::temporalityPreference);
  }
}
