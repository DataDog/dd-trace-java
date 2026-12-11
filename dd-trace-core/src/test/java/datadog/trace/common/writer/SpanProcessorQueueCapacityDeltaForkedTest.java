package datadog.trace.common.writer;

import static datadog.trace.agent.test.utils.OtelMetricCollector.collect;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_TEMPORALITY_PREFERENCE;
import static datadog.trace.api.config.OtlpConfig.Temporality.DELTA;
import static datadog.trace.common.writer.ddagent.Prioritization.FAST_LANE;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import datadog.trace.agent.test.utils.OtelMetricCollector.DataPointEntry;
import datadog.trace.api.Config;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.core.otlp.sdk.OtelSdkSelfMonitoring;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The span processor queue capacity under delta temporality preference. Its own JVM: the preference
 * is read once, when the metric storage loads.
 */
@WithConfig(key = OTLP_METRICS_TEMPORALITY_PREFERENCE, value = "delta")
class SpanProcessorQueueCapacityDeltaForkedTest extends DDCoreJavaSpecification {
  private static final String CAPACITY = "otel.sdk.processor.span.queue.capacity";

  /**
   * Up/down counters stay cumulative even when delta is preferred, so an unchanged queue keeps
   * reporting its absolute capacity on every collection, not 0 after the first.
   */
  @Test
  void queueCapacityStaysCumulativeWhenDeltaIsPreferred() {
    // guards against the test passing with the default cumulative preference
    assertEquals(DELTA, Config.get().getOtlpMetricsTemporalityPreference());
    Config config = mock(Config.class);
    when(config.isOtelSdkSelfMonitoringMetricsActive()).thenReturn(true);
    HealthMetrics sink = OtelSdkSelfMonitoring.healthMetrics(config);
    PayloadDispatcher dispatcher = mock(PayloadDispatcher.class);
    DDAgentWriter writer = new DDAgentWriter(
        new TraceProcessingWorker(
            1024,
            sink,
            dispatcher,
            () -> false,
            FAST_LANE,
            -1,
            MILLISECONDS,
            null
        ),
        dispatcher,
        sink,
        1,
        SECONDS,
        false
    );

    writer.start();
    try {
      for (int collection = 1; collection <= 2; collection++) {
        List<DataPointEntry> points = collect().points(CAPACITY);
        assertEquals(1, points.size(), CAPACITY + " points, collection " + collection);
        assertEquals(
            1024L,
            points.get(0).value.longValue(),
            CAPACITY + ", collection " + collection
        );
      }
    } finally {
      writer.close();
    }
  }
}
