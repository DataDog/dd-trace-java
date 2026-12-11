package datadog.trace.core.otlp.sdk;

import static datadog.trace.agent.test.utils.OtelMetricCollector.collect;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_ENABLED;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_EXPORTER;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_QUEUE_SIZE;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_TEMPORALITY_PREFERENCE;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.OBSERVABLE_COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.OBSERVABLE_UP_DOWN_COUNTER;
import static java.util.Collections.emptyMap;
import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import datadog.trace.agent.test.utils.OtelMetricCollector;
import datadog.trace.agent.test.utils.OtelMetricCollector.DataPointEntry;
import datadog.trace.bootstrap.otel.common.OtelInstrumentationScope;
import datadog.trace.bootstrap.otel.logs.data.OtelLogRecordProcessor;
import datadog.trace.bootstrap.otlp.logs.OtlpLogRecord;
import datadog.trace.core.otlp.logs.OtlpLogsProtoCollector;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;

// OTel logs exported over OTLP, so the log pipeline is registered, with a queue of 2 records. The
// instruments are registered once per JVM and the processor is a JVM-wide singleton, so this test
// needs its own JVM. Cumulative temporality keeps the values independent of background collection.
@WithConfig(key = LOGS_OTEL_ENABLED, value = "true")
@WithConfig(key = LOGS_OTEL_EXPORTER, value = "otlp")
@WithConfig(key = LOGS_OTEL_QUEUE_SIZE, value = "2")
@WithConfig(key = OTLP_METRICS_TEMPORALITY_PREFERENCE, value = "cumulative")
class OtelHealthMetricsLogProcessorForkedTest {
  private static final String CREATED = "otel.sdk.log.created";
  private static final String CAPACITY = "otel.sdk.processor.log.queue.capacity";
  private static final String SIZE = "otel.sdk.processor.log.queue.size";
  private static final String PROCESSED = "otel.sdk.processor.log.processed";

  @Test
  void reportsCreatedLogRecordsAndTheProcessorQueueAndOutcomes() {
    // registers the instruments
    assertNotNull(OtelHealthMetrics.INSTANCE);
    // the third doesn't fit in the queue
    addLogs(3);

    OtelMetricCollector collector = collect();
    assertEquals(3L, value(collector, CREATED, null));
    assertEquals(2L, value(collector, CAPACITY, null));
    assertEquals(2L, value(collector, SIZE, null));
    assertEquals(1L, value(collector, PROCESSED, "queue_full"));
    // hands the 2 queued records on
    OtlpLogsProtoCollector.INSTANCE.waitForLogs(0);
    OtelLogRecordProcessor.INSTANCE.shutdown();
    // rejected
    addLogs(2);

    collector = collect();
    assertEquals(5L, value(collector, CREATED, null));
    assertEquals(0L, value(collector, SIZE, null));
    assertEquals(2L, value(collector, PROCESSED, null));
    assertEquals(1L, value(collector, PROCESSED, "queue_full"));
    assertEquals(2L, value(collector, PROCESSED, "already_shutdown"));
    // log.created has no attributes; the processor metrics carry its component
    assertEquals(emptyMap(), point(collector, CREATED, null).attrs);
    DataPointEntry capacity = point(collector, CAPACITY, null);
    assertEquals("batching_log_processor", capacity.attrs.get("otel.component.type"));
    assertEquals("batching_log_processor/0", capacity.attrs.get("otel.component.name"));
    for (String metric : new String[] {CREATED, CAPACITY, SIZE, PROCESSED}) {
      assertEquals("{log_record}", collector.descriptors.get(metric).getUnit().toString());
      assertEquals("datadog.trace.sdk", collector.scopes.get(metric));
    }
    assertEquals(OBSERVABLE_COUNTER, collector.descriptors.get(CREATED).getType());
    assertEquals(OBSERVABLE_UP_DOWN_COUNTER, collector.descriptors.get(CAPACITY).getType());
    assertEquals(OBSERVABLE_UP_DOWN_COUNTER, collector.descriptors.get(SIZE).getType());
    assertEquals(OBSERVABLE_COUNTER, collector.descriptors.get(PROCESSED).getType());
  }

  private static void addLogs(int count) {
    OtelInstrumentationScope scope = new OtelInstrumentationScope("test", null, null);
    for (int i = 0; i < count; i++) {
      OtelLogRecordProcessor.INSTANCE.addLog(
          new OtlpLogRecord(scope, 1L, 1L, 9, "INFO", "log " + i, emptyMap(), null, null)
      );
    }
  }

  private static long value(OtelMetricCollector collector, String metric, String errorType) {
    return point(collector, metric, errorType).value.longValue();
  }

  /**
   * The only point of {@code metric} with {@code errorType} (null for none).
   */
  private static DataPointEntry point(
      OtelMetricCollector collector,
      String metric,
      String errorType
  ) {
    List<DataPointEntry> points = collector
      .points(metric)
      .stream()
      .filter(point -> Objects.equals(errorType, point.attrs.get("error.type")))
      .collect(toList());
    assertEquals(1, points.size(), metric + " points with " + errorType + ": " + points);
    return points.get(0);
  }
}
