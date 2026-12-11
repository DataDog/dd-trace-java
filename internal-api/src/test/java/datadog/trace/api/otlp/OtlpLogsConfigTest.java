package datadog.trace.api.otlp;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.config.OtlpConfig.Compression.GZIP;
import static datadog.trace.api.config.OtlpConfig.Compression.NONE;
import static datadog.trace.api.config.OtlpConfig.Protocol.GRPC;
import static datadog.trace.api.config.OtlpConfig.Protocol.HTTP_PROTOBUF;
import static datadog.trace.api.otlp.OtlpLogsConfig.OTLP_LOGS_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class OtlpLogsConfigTest {
  @Test
  void readsTheDefaults() {
    OtlpLogsConfig config = TestConfigs.create(OTLP_LOGS_CONFIG_DESC);

    assertFalse(config.configuredEnabled());
    assertNull(config.exporter());
    assertFalse(config.otlpExporterEnabled());
    assertEquals(1000, config.interval());
    assertEquals(30000, config.timeout());
    assertEquals(2048, config.queueSize());
    assertEquals(512, config.batchSize());
    assertNull(config.configuredEndpoint());
    assertEquals(HTTP_PROTOBUF, config.protocol());
    assertEquals(NONE, config.compression());
    assertEquals(30000, config.otlpTimeout());
  }

  @Test
  void readsConfiguredValues() {
    OtlpLogsConfig config =
        TestConfigs.builder()
            .set("DD_LOGS_OTEL_ENABLED", "true")
            .set("DD_LOGS_OTEL_EXPORTER", "OTLP")
            .set("DD_LOGS_OTEL_INTERVAL", "500")
            .set("DD_LOGS_OTEL_TIMEOUT", "20000")
            .set("DD_LOGS_OTEL_QUEUE_SIZE", "100")
            .set("DD_LOGS_OTEL_BATCH_SIZE", "10")
            .set("DD_OTLP_LOGS_ENDPOINT", "http://collector:4317")
            .set("DD_OTLP_LOGS_PROTOCOL", "grpc")
            .set("DD_OTLP_LOGS_COMPRESSION", "gzip")
            .set("DD_OTLP_LOGS_TIMEOUT", "5000")
            .build()
            .load(OTLP_LOGS_CONFIG_DESC);

    assertTrue(config.configuredEnabled());
    assertEquals("OTLP", config.exporter());
    assertTrue(config.otlpExporterEnabled());
    assertEquals(500, config.interval());
    assertEquals(20000, config.timeout());
    assertEquals(100, config.queueSize());
    assertEquals(10, config.batchSize());
    assertEquals("http://collector:4317", config.configuredEndpoint());
    assertEquals(GRPC, config.protocol());
    assertEquals(GZIP, config.compression());
    assertEquals(5000, config.otlpTimeout());
  }

  @TableTest({
    "scenario           | key                     | value | interval | timeout | queueSize | batchSize",
    "negative interval  | DD_LOGS_OTEL_INTERVAL   | -1    | 1000     | 30000   | 2048      | 512      ",
    "zero interval      | DD_LOGS_OTEL_INTERVAL   | 0     | 0        | 30000   | 2048      | 512      ",
    "negative timeout   | DD_LOGS_OTEL_TIMEOUT    | -1    | 1000     | 30000   | 2048      | 512      ",
    "zero queue size    | DD_LOGS_OTEL_QUEUE_SIZE | 0     | 1000     | 30000   | 2048      | 512      ",
    "zero batch size    | DD_LOGS_OTEL_BATCH_SIZE | 0     | 1000     | 30000   | 2048      | 512      ",
    "invalid batch size | DD_LOGS_OTEL_BATCH_SIZE | x     | 1000     | 30000   | 2048      | 512      "
  })
  void replacesInvalidValuesByTheDefault(
      String key, String value, int interval, int timeout, int queueSize, int batchSize) {
    OtlpLogsConfig config = TestConfigs.create(OTLP_LOGS_CONFIG_DESC, key, value);

    assertEquals(interval, config.interval());
    assertEquals(timeout, config.timeout());
    assertEquals(queueSize, config.queueSize());
    assertEquals(batchSize, config.batchSize());
  }

  @TableTest({
    "scenario                     | exportTimeout | otlpTimeout | expected",
    "default                      |               |             | 30000   ",
    "shorter export timeout       | 10000         |             | 10000   ",
    "longer export timeout capped | 60000         |             | 30000   ",
    "configured                   | 10000         | 20000       | 20000   ",
    "negative                     | 10000         | -1          | 10000   "
  })
  void defaultsTheOtlpTimeoutToTheExportTimeout(
      String exportTimeout, String otlpTimeout, int expected) {
    OtlpLogsConfig config =
        TestConfigs.builder()
            .set("DD_LOGS_OTEL_TIMEOUT", exportTimeout)
            .set("DD_OTLP_LOGS_TIMEOUT", otlpTimeout)
            .build()
            .load(OTLP_LOGS_CONFIG_DESC);

    assertEquals(expected, config.otlpTimeout());
  }

  @Test
  void holdsTheActivationAsBuildTimeSetting() {
    OtlpLogsConfig config =
        TestConfigs.builder()
            .set("DD_LOGS_OTEL_ENABLED", "true")
            .buildTime()
            .build()
            .load(OTLP_LOGS_CONFIG_DESC);

    assertTrue(config.configuredEnabled());
    assertRuntimeKeyAtBuildTime(
        "OtlpLogsConfig.exporter()", "DD_LOGS_OTEL_EXPORTER", config::exporter);
    assertRuntimeKeyAtBuildTime(
        "OtlpLogsConfig.protocol()", "DD_OTLP_LOGS_PROTOCOL", config::protocol);
  }
}
