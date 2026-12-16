package datadog.trace.api;

import static datadog.trace.api.config.GeneralConfig.TRACE_OTEL_SEMANTICS_ENABLED;
import static datadog.trace.api.config.OtlpConfig.TRACE_OTEL_EXPORTER;
import static datadog.trace.api.config.TracerConfig.ENABLE_TRACE_AGENT_V05;
import static datadog.trace.api.config.TracerConfig.PARTIAL_FLUSH_ENABLED;
import static datadog.trace.api.config.TracerConfig.PARTIAL_FLUSH_MIN_SPANS;
import static datadog.trace.api.config.TracerConfig.TRACE_FLUSH_INTERVAL;
import static datadog.trace.api.config.TracerConfig.TRACE_KEEP_LATENCY_THRESHOLD_MS;
import static datadog.trace.api.config.TracerConfig.TRACE_LONG_RUNNING_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_LONG_RUNNING_FLUSH_INTERVAL;
import static datadog.trace.api.config.TracerConfig.TRACE_LONG_RUNNING_INITIAL_FLUSH_INTERVAL;
import static datadog.trace.api.config.TracerConfig.TRACE_POST_PROCESSING_TIMEOUT;
import static datadog.trace.api.config.TracerConfig.TRACE_REPORT_HOSTNAME;
import static datadog.trace.api.config.TracerConfig.TRACE_STRICT_WRITES_ENABLED;
import static datadog.trace.api.config.TracerConfig.WRITER_BAGGAGE_INJECT;
import static datadog.trace.api.config.TracerConfig.WRITER_LINKS_INJECT;
import static datadog.trace.api.config.TracerConfig.WRITER_TYPE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.tabletest.junit.TableTest;

/** Tests that {@link Config} delegates to the trace writer config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigWriterTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = ENABLE_TRACE_AGENT_V05, value = "true")
  @WithConfig(key = PARTIAL_FLUSH_ENABLED, value = "false")
  @WithConfig(key = PARTIAL_FLUSH_MIN_SPANS, value = "15")
  @WithConfig(key = TRACE_FLUSH_INTERVAL, value = "2.5")
  @WithConfig(key = TRACE_LONG_RUNNING_ENABLED, value = "true")
  @WithConfig(key = TRACE_LONG_RUNNING_INITIAL_FLUSH_INTERVAL, value = "30")
  @WithConfig(key = TRACE_LONG_RUNNING_FLUSH_INTERVAL, value = "250")
  @WithConfig(key = TRACE_KEEP_LATENCY_THRESHOLD_MS, value = "200")
  @WithConfig(key = TRACE_POST_PROCESSING_TIMEOUT, value = "500")
  @WithConfig(key = TRACE_STRICT_WRITES_ENABLED, value = "true")
  @WithConfig(key = TRACE_REPORT_HOSTNAME, value = "true")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertEquals(ProtocolVersion.V0_5, config.getProtocolVersion());
    assertEquals(0, config.getPartialFlushMinSpans());
    assertEquals(2.5f, config.getTraceFlushIntervalSeconds());
    assertTrue(config.isLongRunningTraceEnabled());
    assertEquals(30L, config.getLongRunningTraceInitialFlushInterval());
    assertEquals(250L, config.getLongRunningTraceFlushInterval());
    assertEquals(200, config.getTraceKeepLatencyThreshold());
    assertTrue(config.isTraceKeepLatencyThresholdEnabled());
    assertEquals(500L, config.getTracePostProcessingTimeout());
    assertTrue(config.isTraceStrictWritesEnabled());
    assertTrue(config.isReportHostName());
  }

  @Test
  @SuppressWarnings("deprecation")
  void readsTheDefaults() {
    Config config = Config.get();

    assertEquals("DDAgentWriter", config.getWriterType());
    assertTrue(config.isInjectBaggageAsTagsEnabled());
    assertTrue(config.isInjectLinksAsTagsEnabled());
    assertEquals(ProtocolVersion.V0_4, config.getProtocolVersion());
    assertEquals(1000, config.getPartialFlushMinSpans());
    assertEquals(1f, config.getTraceFlushIntervalSeconds());
    assertFalse(config.isLongRunningTraceEnabled());
    assertFalse(config.isTraceKeepLatencyThresholdEnabled());
    assertEquals(1000L, config.getTracePostProcessingTimeout());
    assertFalse(config.isTraceStrictWritesEnabled());
    assertFalse(config.isReportHostName());
  }

  @TableTest({
    "scenario                       | exporter | semantics | writerType    | expected     ",
    "default                        |          |           |               | DDAgentWriter",
    "OTLP exporter                  | otlp     |           |               | OtlpWriter   ",
    "OTLP exporter in upper case    | OTLP     |           |               | OtlpWriter   ",
    "configured writer              |          |           | LoggingWriter | LoggingWriter",
    "configured writer over OTLP    | otlp     |           | DDAgentWriter | DDAgentWriter",
    "OTel semantics                 |          | true      |               | OtlpWriter   ",
    "OTel semantics over configured |          | true      | LoggingWriter | OtlpWriter   ",
    "OTel semantics disabled        |          | false     | LoggingWriter | LoggingWriter"
  })
  void picksTheWriterType(
      @Nullable String exporter,
      @Nullable String semantics,
      @Nullable String writerType,
      String expected) {
    Config config =
        config(
            TRACE_OTEL_EXPORTER, exporter,
            TRACE_OTEL_SEMANTICS_ENABLED, semantics,
            WRITER_TYPE, writerType);

    assertEquals(expected, config.getWriterType());
    assertEquals(writerType, config.getWriterConfig().configuredWriterType());
  }

  @TableTest({
    "scenario                      | exporter | semantics | baggage | links | expectedBaggage | expectedLinks",
    "default                       |          |           |         |       | true            | true         ",
    "OTLP exporter                 | otlp     |           |         |       | false           | false        ",
    "OTel semantics                |          | true      |         |       | false           | false        ",
    "configured                    |          |           | false   | false | false           | false        ",
    "configured over OTLP          | otlp     |           | true    | 1     | true            | true         ",
    "configured over semantics     |          | true      | TRUE    | true  | true            | true         ",
    "invalid falls back to default | otlp     |           | maybe   | maybe | false           | false        "
  })
  void picksTheTagInjections(
      @Nullable String exporter,
      @Nullable String semantics,
      @Nullable String baggage,
      @Nullable String links,
      boolean expectedBaggage,
      boolean expectedLinks) {
    Config config =
        config(
            TRACE_OTEL_EXPORTER, exporter,
            TRACE_OTEL_SEMANTICS_ENABLED, semantics,
            WRITER_BAGGAGE_INJECT, baggage,
            WRITER_LINKS_INJECT, links);

    assertEquals(expectedBaggage, config.isInjectBaggageAsTagsEnabled());
    assertEquals(expectedLinks, config.isInjectLinksAsTagsEnabled());
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(WRITER_TYPE, "LoggingWriter");

    Config config = Config.get(properties);

    assertEquals("LoggingWriter", config.getWriterConfig().configuredWriterType());
    assertNull(Config.get().getWriterConfig().configuredWriterType());
  }

  private static Config config(@Nullable String... namesAndValues) {
    Properties properties = new Properties();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      if (namesAndValues[i + 1] != null) {
        properties.setProperty(namesAndValues[i], namesAndValues[i + 1]);
      }
    }
    return Config.get(properties);
  }
}
