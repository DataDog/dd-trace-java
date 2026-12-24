package datadog.trace.common.writer;

import static datadog.trace.agent.test.utils.OtelMetricCollector.collect;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_TEMPORALITY_PREFERENCE;
import static datadog.trace.api.config.OtlpConfig.Temporality.DELTA;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.agent.test.utils.OtelMetricCollector.DataPointEntry;
import datadog.trace.api.Config;
import datadog.trace.common.writer.ddagent.SpanBudget;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.otlp.sdk.OtelSdkSelfMonitoring;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The span processor queue size under delta temporality preference. Its own JVM: the preference is
 * read once, when the metric storage loads, and the sink keeps the budgets registered with it.
 */
@WithConfig(key = OTLP_METRICS_TEMPORALITY_PREFERENCE, value = "delta")
class SpanProcessorQueueSizeDeltaForkedTest extends DDCoreJavaSpecification {
  private static final String QUEUE_SIZE = "otel.sdk.processor.span.queue.size";

  /**
   * Up/down counters stay cumulative even when delta is preferred, so spans held across collections
   * are reported in full on every collection, not 0 after the first.
   */
  @Test
  void queueSizeStaysCumulativeWhenDeltaIsPreferred() {
    // guards against the test passing with the default cumulative preference
    assertEquals(DELTA, Config.get().getOtlpMetricsTemporalityPreference());
    Config config = mock(Config.class);
    when(config.isOtelSdkSelfMonitoringMetricsActive()).thenReturn(true);
    SpanBudget budget = SpanBudget.of(100);
    OtelSdkSelfMonitoring.healthMetrics(config).onSpanBudget(budget);
    assertTrue(budget.tryAdmitKept(5));

    for (int collection = 1; collection <= 2; collection++) {
      List<DataPointEntry> points = collect().points(QUEUE_SIZE);
      assertEquals(1, points.size(), QUEUE_SIZE + " points, collection " + collection);
      assertEquals(5L, points.get(0).value.longValue(), QUEUE_SIZE + ", collection " + collection);
    }
  }
}
