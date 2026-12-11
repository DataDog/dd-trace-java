package datadog.trace.api.otlp;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.config.OtlpConfig.Compression.GZIP;
import static datadog.trace.api.config.OtlpConfig.Compression.NONE;
import static datadog.trace.api.config.OtlpConfig.Protocol.GRPC;
import static datadog.trace.api.config.OtlpConfig.Protocol.HTTP_PROTOBUF;
import static datadog.trace.api.otlp.OtlpTracesConfig.OTLP_TRACES_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class OtlpTracesConfigTest {
  @Test
  void readsTheDefaults() {
    OtlpTracesConfig config = TestConfigs.create(OTLP_TRACES_CONFIG_DESC);

    assertFalse(config.configuredEnabled());
    assertNull(config.configuredExporter());
    assertNull(config.configuredEndpoint());
    assertEquals(HTTP_PROTOBUF, config.protocol());
    assertEquals(NONE, config.compression());
    assertEquals(10000, config.otlpTimeout());
  }

  @Test
  void readsConfiguredValues() {
    OtlpTracesConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_OTEL_ENABLED", "true")
            .set("DD_TRACE_OTEL_EXPORTER", "otlp")
            .set("DD_OTLP_TRACES_ENDPOINT", "http://collector:4317")
            .set("DD_OTLP_TRACES_PROTOCOL", "grpc")
            .set("DD_OTLP_TRACES_COMPRESSION", "gzip")
            .set("DD_OTLP_TRACES_TIMEOUT", "5000")
            .build()
            .load(OTLP_TRACES_CONFIG_DESC);

    assertTrue(config.configuredEnabled());
    assertEquals("otlp", config.configuredExporter());
    assertEquals("http://collector:4317", config.configuredEndpoint());
    assertEquals(GRPC, config.protocol());
    assertEquals(GZIP, config.compression());
    assertEquals(5000, config.otlpTimeout());
  }

  @TableTest({
    "scenario | value   | expected",
    "zero     | 0       | 0       ",
    "negative | -34     | 10000   ",
    "invalid  | invalid | 10000   "
  })
  void replacesAnInvalidOtlpTimeoutByTheDefault(String value, int expected) {
    OtlpTracesConfig config =
        TestConfigs.create(OTLP_TRACES_CONFIG_DESC, "DD_OTLP_TRACES_TIMEOUT", value);

    assertEquals(expected, config.otlpTimeout());
  }

  @Test
  void skipsAnInvalidProtocol() {
    OtlpTracesConfig config =
        TestConfigs.create(OTLP_TRACES_CONFIG_DESC, "DD_OTLP_TRACES_PROTOCOL", "invalid");

    assertEquals(HTTP_PROTOBUF, config.protocol());
  }

  @Test
  void holdsTheActivationAsBuildTimeSetting() {
    OtlpTracesConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_OTEL_ENABLED", "true")
            .buildTime()
            .build()
            .load(OTLP_TRACES_CONFIG_DESC);

    assertTrue(config.configuredEnabled());
    assertRuntimeKeyAtBuildTime(
        "OtlpTracesConfig.configuredExporter()",
        "DD_TRACE_OTEL_EXPORTER",
        config::configuredExporter);
  }
}
