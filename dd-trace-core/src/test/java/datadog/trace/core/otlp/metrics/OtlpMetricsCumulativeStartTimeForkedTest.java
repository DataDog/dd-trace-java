package datadog.trace.core.otlp.metrics;

import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_TEMPORALITY_PREFERENCE;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.COUNTER_TEMPORALITY;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.HISTOGRAM_TEMPORALITY;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.OBSERVABLE_COUNTER_TEMPORALITY;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.TEMPORALITY_CUMULATIVE;
import static datadog.trace.core.otlp.metrics.OtlpStartTimes.ONE_POINT_PER_TYPE;
import static datadog.trace.core.otlp.metrics.OtlpStartTimes.jsonStartTimes;
import static datadog.trace.core.otlp.metrics.OtlpStartTimes.protoStartTimes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.trace.api.time.ControllableTimeSource;
import datadog.trace.core.otlp.common.OtlpPayload;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Checks the start time of data points with the {@code cumulative} temporality preference. All the
 * points of a cumulative stream must share one start time, otherwise consumers such as the
 * Collector's {@code cumulativetodelta} processor see each point as a reset.
 *
 * <p>Forked because {@link OtlpMetricsTemporality} reads the preference once per JVM.
 */
@WithConfig(key = OTLP_METRICS_TEMPORALITY_PREFERENCE, value = "cumulative")
class OtlpMetricsCumulativeStartTimeForkedTest {

  private static final long CREATED = TimeUnit.SECONDS.toNanos(1330837567);
  private static final long FIRST_COLLECTION = CREATED + TimeUnit.SECONDS.toNanos(10);
  private static final long SECOND_COLLECTION = FIRST_COLLECTION + TimeUnit.SECONDS.toNanos(10);

  @Test
  void preferenceIsCumulative() {
    assertEquals(TEMPORALITY_CUMULATIVE, COUNTER_TEMPORALITY);
    assertEquals(TEMPORALITY_CUMULATIVE, OBSERVABLE_COUNTER_TEMPORALITY);
    assertEquals(TEMPORALITY_CUMULATIVE, HISTOGRAM_TEMPORALITY);
  }

  @Test
  void protoCumulativePointsKeepTheirStartTimeAcrossCollections() throws IOException {
    ControllableTimeSource timeSource = new ControllableTimeSource();
    timeSource.set(CREATED);
    OtlpMetricsProtoCollector collector = new OtlpMetricsProtoCollector(timeSource);

    for (long now : new long[] {FIRST_COLLECTION, SECOND_COLLECTION}) {
      timeSource.set(now);
      assertAllCumulativeStartAt(
          CREATED, protoStartTimes(collector.collectMetrics(ONE_POINT_PER_TYPE)));
    }
  }

  @Test
  void jsonCumulativePointsKeepTheirStartTimeAcrossCollections() throws IOException {
    ControllableTimeSource timeSource = new ControllableTimeSource();
    timeSource.set(CREATED);
    OtlpMetricsJsonCollector collector = new OtlpMetricsJsonCollector(timeSource);

    for (long now : new long[] {FIRST_COLLECTION, SECOND_COLLECTION}) {
      timeSource.set(now);
      assertAllCumulativeStartAt(
          CREATED, jsonStartTimes(collector.collectMetrics(ONE_POINT_PER_TYPE)));
    }
  }

  @Test
  void protoForcedDeltaHistogramKeepsTheSlidingWindow() throws IOException {
    ControllableTimeSource timeSource = new ControllableTimeSource();
    timeSource.set(CREATED);
    OtlpMetricsProtoCollector collector = new OtlpMetricsProtoCollector(timeSource, true);

    timeSource.set(FIRST_COLLECTION);
    collector.collectMetrics(ONE_POINT_PER_TYPE);
    timeSource.set(SECOND_COLLECTION);
    Map<String, Long> startTimes = protoStartTimes(collector.collectMetrics(ONE_POINT_PER_TYPE));

    assertEquals(FIRST_COLLECTION, startTimes.get("HISTOGRAM"));
    assertEquals(CREATED, startTimes.get("COUNTER"));
  }

  @Test
  void jsonForcedDeltaHistogramKeepsTheSlidingWindow() throws IOException {
    ControllableTimeSource timeSource = new ControllableTimeSource();
    timeSource.set(CREATED);
    OtlpMetricsJsonCollector collector = new OtlpMetricsJsonCollector(timeSource, true);

    timeSource.set(FIRST_COLLECTION);
    collector.collectMetrics(ONE_POINT_PER_TYPE);
    timeSource.set(SECOND_COLLECTION);
    Map<String, Long> startTimes = jsonStartTimes(collector.collectMetrics(ONE_POINT_PER_TYPE));

    assertEquals(FIRST_COLLECTION, startTimes.get("HISTOGRAM"));
    assertEquals(CREATED, startTimes.get("COUNTER"));
  }

  @Test
  void explicitWindowDoesNotMoveCumulativeStartTime() throws IOException {
    ControllableTimeSource timeSource = new ControllableTimeSource();
    timeSource.set(CREATED);
    OtlpMetricsProtoCollector proto = new OtlpMetricsProtoCollector(timeSource);
    OtlpMetricsJsonCollector json = new OtlpMetricsJsonCollector(timeSource);

    OtlpPayload protoPayload =
        proto.collectMetrics(ONE_POINT_PER_TYPE, FIRST_COLLECTION, SECOND_COLLECTION);
    OtlpPayload jsonPayload =
        json.collectMetrics(ONE_POINT_PER_TYPE, FIRST_COLLECTION, SECOND_COLLECTION);

    assertAllCumulativeStartAt(CREATED, protoStartTimes(protoPayload));
    assertAllCumulativeStartAt(CREATED, jsonStartTimes(jsonPayload));
  }

  private static void assertAllCumulativeStartAt(long expected, Map<String, Long> startTimes) {
    for (String name :
        new String[] {
          "COUNTER",
          "OBSERVABLE_COUNTER",
          "HISTOGRAM",
          "UP_DOWN_COUNTER",
          "OBSERVABLE_UP_DOWN_COUNTER"
        }) {
      assertEquals(expected, startTimes.get(name), "start_time_unix_nano of " + name);
    }
    assertNull(startTimes.get("GAUGE"), "gauges have no start time");
  }
}
