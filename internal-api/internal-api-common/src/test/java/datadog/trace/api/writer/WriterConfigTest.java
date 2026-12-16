package datadog.trace.api.writer;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.writer.WriterConfig.WRITER_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import datadog.trace.api.ProtocolVersion;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class WriterConfigTest {
  @Test
  void readsDeclaredDefaults() {
    WriterConfig config = TestConfigs.create(WRITER_CONFIG_DESC);

    assertNull(config.configuredWriterType());
    assertNull(config.configuredBaggageInjectEnabled());
    assertNull(config.configuredLinksInjectEnabled());
    assertEquals(ProtocolVersion.V0_4, config.protocolVersion());
    assertEquals("FAST_LANE", config.prioritizationType());
    assertTrue(config.partialFlushEnabled());
    assertEquals(1000, config.partialFlushMinSpans());
    assertEquals(1f, config.flushInterval());
    assertFalse(config.longRunningEnabled());
    assertEquals(20L, config.longRunningInitialFlushInterval());
    assertEquals(120L, config.longRunningFlushInterval());
    assertEquals(0, config.keepLatencyThresholdMs());
    assertFalse(config.keepLatencyThresholdEnabled());
    assertEquals(1000L, config.postProcessingTimeout());
    assertFalse(config.strictWritesEnabled());
    assertFalse(config.reportHostName());
  }

  @Test
  void readsConfiguredValues() {
    WriterConfig config =
        TestConfigs.builder()
            .set("DD_WRITER_TYPE", "LoggingWriter")
            .set("DD_WRITER_BAGGAGE_INJECT", "false")
            .set("DD_WRITER_LINKS_INJECT", "true")
            .set("DD_TRACE_AGENT_PROTOCOL_VERSION", "1.0")
            .set("DD_PRIORITIZATION_TYPE", "ENSURE_TRACE")
            .set("DD_TRACE_PARTIAL_FLUSH_MIN_SPANS", "15")
            .set("DD_TRACE_FLUSH_INTERVAL", "0.5")
            .set("DD_TRACE_EXPERIMENTAL_LONG_RUNNING_ENABLED", "true")
            .set("DD_TRACE_EXPERIMENTAL_LONG_RUNNING_INITIAL_FLUSH_INTERVAL", "30")
            .set("DD_TRACE_EXPERIMENTAL_LONG_RUNNING_FLUSH_INTERVAL", "250")
            .set("DD_TRACE_EXPERIMENTAL_KEEP_LATENCY_THRESHOLD_MS", "200")
            .set("DD_TRACE_POST_PROCESSING_TIMEOUT", "500")
            .set("DD_TRACE_STRICT_WRITES_ENABLED", "true")
            .set("DD_TRACE_REPORT_HOSTNAME", "true")
            .build()
            .load(WRITER_CONFIG_DESC);

    assertEquals("LoggingWriter", config.configuredWriterType());
    assertEquals(Boolean.FALSE, config.configuredBaggageInjectEnabled());
    assertEquals(Boolean.TRUE, config.configuredLinksInjectEnabled());
    assertEquals(ProtocolVersion.V1_0, config.protocolVersion());
    assertEquals("ENSURE_TRACE", config.prioritizationType());
    assertEquals(15, config.partialFlushMinSpans());
    assertEquals(0.5f, config.flushInterval());
    assertTrue(config.longRunningEnabled());
    assertEquals(30L, config.longRunningInitialFlushInterval());
    assertEquals(250L, config.longRunningFlushInterval());
    assertEquals(200, config.keepLatencyThresholdMs());
    assertEquals(500L, config.postProcessingTimeout());
    assertTrue(config.strictWritesEnabled());
    assertTrue(config.reportHostName());
  }

  @TableTest({
    "scenario              | version | v05Enabled | expected",
    "default               |         |            | V0_4    ",
    "0.4                   | 0.4     |            | V0_4    ",
    "0.5                   | 0.5     |            | V0_5    ",
    "1.0                   | 1.0     |            | V1_0    ",
    "unknown               | 2.0     |            | V0_4    ",
    "legacy flag           |         | true       | V0_5    ",
    "legacy flag over 0.4  | 0.4     | true       | V0_5    ",
    "legacy flag under 1.0 | 1.0     | true       | V1_0    ",
    "legacy flag disabled  | 0.5     | false      | V0_5    ",
    "invalid legacy flag   |         | yes        | V0_4    "
  })
  void picksTheProtocolVersion(
      @Nullable String version, @Nullable String v05Enabled, ProtocolVersion expected) {
    WriterConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_AGENT_PROTOCOL_VERSION", version)
            .set("DD_TRACE_AGENT_V0_5_ENABLED", v05Enabled)
            .build()
            .load(WRITER_CONFIG_DESC);

    assertEquals(expected, config.protocolVersion());
  }

  @TableTest({
    "scenario         | enabled | minSpans | expected",
    "default          |         |          | 1000    ",
    "configured       |         | 15       | 15      ",
    "disabled         | false   | 15       | 0       ",
    "numeric disabled | 0       |          | 0       ",
    "invalid switch   | nope    | 15       | 15      ",
    "invalid count    |         | many     | 1000    "
  })
  void readsThePartialFlushMinSpans(
      @Nullable String enabled, @Nullable String minSpans, int expected) {
    WriterConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_PARTIAL_FLUSH_ENABLED", enabled)
            .set("DD_TRACE_PARTIAL_FLUSH_MIN_SPANS", minSpans)
            .build()
            .load(WRITER_CONFIG_DESC);

    assertEquals(expected, config.partialFlushMinSpans());
  }

  @TableTest({
    "scenario                | partialFlush | threshold | expected",
    "default                 |              |           | false   ",
    "threshold with flush    |              | 200       | false   ",
    "threshold without flush | false        | 200       | true    ",
    "zero threshold          | false        | 0         | false   ",
    "negative threshold      | false        | -1        | false   "
  })
  void enablesTheLatencyThresholdWithoutPartialFlush(
      @Nullable String partialFlush, @Nullable String threshold, boolean expected) {
    WriterConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_PARTIAL_FLUSH_ENABLED", partialFlush)
            .set("DD_TRACE_EXPERIMENTAL_KEEP_LATENCY_THRESHOLD_MS", threshold)
            .build()
            .load(WRITER_CONFIG_DESC);

    assertEquals(expected, config.keepLatencyThresholdEnabled());
  }

  @TableTest({
    "scenario         | enabled | interval | expected",
    "default          | true    |          | 20      ",
    "lower bound      | true    | 10       | 10      ",
    "upper bound      | true    | 450      | 450     ",
    "too low          | true    | 9        | 20      ",
    "too high         | true    | 451      | 20      ",
    "invalid          | true    | soon     | 20      ",
    "disabled too low | false   | 9        | 9       "
  })
  void validatesTheLongRunningInitialFlushInterval(
      String enabled, @Nullable String interval, long expected) {
    WriterConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_EXPERIMENTAL_LONG_RUNNING_ENABLED", enabled)
            .set("DD_TRACE_EXPERIMENTAL_LONG_RUNNING_INITIAL_FLUSH_INTERVAL", interval)
            .build()
            .load(WRITER_CONFIG_DESC);

    assertEquals(expected, config.longRunningInitialFlushInterval());
  }

  @TableTest({
    "scenario          | enabled | interval | expected",
    "default           | true    |          | 120     ",
    "lower bound       | true    | 20       | 20      ",
    "upper bound       | true    | 450      | 450     ",
    "too low           | true    | 19       | 120     ",
    "too high          | true    | 451      | 120     ",
    "invalid           | true    | later    | 120     ",
    "disabled too high | false   | 451      | 451     "
  })
  void validatesTheLongRunningFlushInterval(
      String enabled, @Nullable String interval, long expected) {
    WriterConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_EXPERIMENTAL_LONG_RUNNING_ENABLED", enabled)
            .set("DD_TRACE_EXPERIMENTAL_LONG_RUNNING_FLUSH_INTERVAL", interval)
            .build()
            .load(WRITER_CONFIG_DESC);

    assertEquals(expected, config.longRunningFlushInterval());
  }

  @TableTest({
    "scenario   | value   | expected",
    "unset      |         |         ",
    "false      | false   | false   ",
    "numeric    | 1       | true    ",
    "upper case | FALSE   | false   ",
    "invalid    | perhaps |         "
  })
  void readsTheBaggageInjectionAsSet(@Nullable String value, @Nullable Boolean expected) {
    WriterConfig config = TestConfigs.create(WRITER_CONFIG_DESC, "DD_WRITER_BAGGAGE_INJECT", value);

    assertEquals(expected, config.configuredBaggageInjectEnabled());
  }

  @Test
  void holdsNoBuildTimeSetting() {
    WriterConfig config = TestConfigs.builder().buildTime().build().load(WRITER_CONFIG_DESC);

    assertRuntimeKeyAtBuildTime(
        "WriterConfig.configuredWriterType()", "DD_WRITER_TYPE", config::configuredWriterType);
    assertRuntimeKeyAtBuildTime(
        "WriterConfig.partialFlushEnabled()",
        "DD_TRACE_PARTIAL_FLUSH_ENABLED",
        config::partialFlushEnabled);
  }
}
