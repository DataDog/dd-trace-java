package datadog.trace.core.otlp.metrics;

import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.GAUGE;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.HISTOGRAM;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.OBSERVABLE_COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.OBSERVABLE_UP_DOWN_COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.UP_DOWN_COUNTER;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.time.ControllableTimeSource;
import datadog.trace.bootstrap.otel.metrics.OtelInstrumentType;
import datadog.trace.core.otlp.metrics.OtlpStartTimes.Encoding;
import datadog.trace.core.otlp.metrics.OtlpStartTimes.StartTimesCollector;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Checks the start time of data points with the default {@code delta} temporality preference:
 * counters and histograms are DELTA, so their points start at the previous collection; up/down
 * counters stay CUMULATIVE, so their points keep the collector's start time.
 */
class OtlpMetricsStartTimeTest {

  private static final long CREATED = TimeUnit.SECONDS.toNanos(1330837567);
  private static final long FIRST_COLLECTION = CREATED + TimeUnit.SECONDS.toNanos(10);
  private static final long SECOND_COLLECTION = FIRST_COLLECTION + TimeUnit.SECONDS.toNanos(10);

  @ParameterizedTest
  @EnumSource(Encoding.class)
  void deltaPointsSlideWhileCumulativePointsKeepTheirStartTime(Encoding encoding)
      throws IOException {
    ControllableTimeSource timeSource = new ControllableTimeSource();
    timeSource.set(CREATED);
    StartTimesCollector collector = encoding.newCollector(timeSource, false);

    timeSource.set(FIRST_COLLECTION);
    Map<OtelInstrumentType, Long> first = collector.collect();
    timeSource.set(SECOND_COLLECTION);
    Map<OtelInstrumentType, Long> second = collector.collect();

    for (Map<OtelInstrumentType, Long> startTimes : asList(first, second)) {
      assertEquals(CREATED, startTimes.get(UP_DOWN_COUNTER));
      assertEquals(CREATED, startTimes.get(OBSERVABLE_UP_DOWN_COUNTER));
      assertTrue(startTimes.containsKey(GAUGE));
      assertNull(startTimes.get(GAUGE), "gauges have no start time");
    }
    for (OtelInstrumentType delta : asList(COUNTER, OBSERVABLE_COUNTER, HISTOGRAM)) {
      assertEquals(CREATED, first.get(delta), "first start_time_unix_nano of " + delta);
      assertEquals(FIRST_COLLECTION, second.get(delta), "second start_time_unix_nano of " + delta);
    }
  }

  @ParameterizedTest
  @EnumSource(Encoding.class)
  void explicitWindowOnlyAppliesToDeltaPoints(Encoding encoding) throws IOException {
    ControllableTimeSource timeSource = new ControllableTimeSource();
    timeSource.set(CREATED);
    StartTimesCollector collector = encoding.newCollector(timeSource, false);

    Map<OtelInstrumentType, Long> startTimes =
        collector.collect(FIRST_COLLECTION, SECOND_COLLECTION);

    assertEquals(FIRST_COLLECTION, startTimes.get(COUNTER));
    assertEquals(FIRST_COLLECTION, startTimes.get(HISTOGRAM));
    assertEquals(CREATED, startTimes.get(UP_DOWN_COUNTER));
    assertEquals(CREATED, startTimes.get(OBSERVABLE_UP_DOWN_COUNTER));
  }
}
