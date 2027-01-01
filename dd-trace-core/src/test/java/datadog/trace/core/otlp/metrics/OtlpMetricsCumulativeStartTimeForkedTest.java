package datadog.trace.core.otlp.metrics;

import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_TEMPORALITY_PREFERENCE;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.GAUGE;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.HISTOGRAM;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.COUNTER_TEMPORALITY;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.HISTOGRAM_TEMPORALITY;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.OBSERVABLE_COUNTER_TEMPORALITY;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.TEMPORALITY_CUMULATIVE;
import static datadog.trace.core.otlp.metrics.OtlpStartTimes.TYPES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.trace.api.time.ControllableTimeSource;
import datadog.trace.bootstrap.otel.metrics.OtelInstrumentType;
import datadog.trace.core.otlp.metrics.OtlpStartTimes.Encoding;
import datadog.trace.core.otlp.metrics.OtlpStartTimes.StartTimesCollector;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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

  @ParameterizedTest
  @EnumSource(Encoding.class)
  void cumulativePointsKeepTheirStartTimeAcrossCollections(Encoding encoding) throws IOException {
    ControllableTimeSource timeSource = new ControllableTimeSource();
    timeSource.set(CREATED);
    StartTimesCollector collector = encoding.newCollector(timeSource, false);

    for (long now : new long[] {FIRST_COLLECTION, SECOND_COLLECTION}) {
      timeSource.set(now);
      assertAllCumulativeStartAt(CREATED, collector.collect());
    }
  }

  @ParameterizedTest
  @EnumSource(Encoding.class)
  void forcedDeltaHistogramKeepsTheSlidingWindow(Encoding encoding) throws IOException {
    ControllableTimeSource timeSource = new ControllableTimeSource();
    timeSource.set(CREATED);
    StartTimesCollector collector = encoding.newCollector(timeSource, true);

    timeSource.set(FIRST_COLLECTION);
    collector.collect();
    timeSource.set(SECOND_COLLECTION);
    Map<OtelInstrumentType, Long> startTimes = collector.collect();

    assertEquals(FIRST_COLLECTION, startTimes.get(HISTOGRAM));
    assertEquals(CREATED, startTimes.get(COUNTER));
  }

  @ParameterizedTest
  @EnumSource(Encoding.class)
  void explicitWindowDoesNotMoveCumulativeStartTime(Encoding encoding) throws IOException {
    ControllableTimeSource timeSource = new ControllableTimeSource();
    timeSource.set(CREATED);
    StartTimesCollector collector = encoding.newCollector(timeSource, false);

    assertAllCumulativeStartAt(CREATED, collector.collect(FIRST_COLLECTION, SECOND_COLLECTION));
  }

  private static void assertAllCumulativeStartAt(
      long expected, Map<OtelInstrumentType, Long> startTimes) {
    for (OtelInstrumentType type : TYPES) {
      if (type == GAUGE) {
        assertNull(startTimes.get(type), "gauges have no start time");
      } else {
        assertEquals(expected, startTimes.get(type), "start_time_unix_nano of " + type);
      }
    }
  }
}
