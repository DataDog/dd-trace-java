package datadog.trace.core.otlp.metrics;

import static datadog.trace.api.config.OtlpConfig.Temporality.CUMULATIVE;
import static datadog.trace.api.config.OtlpConfig.Temporality.DELTA;
import static datadog.trace.api.config.OtlpConfig.Temporality.LOWMEMORY;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.GAUGE;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.HISTOGRAM;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.OBSERVABLE_COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.OBSERVABLE_GAUGE;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.OBSERVABLE_UP_DOWN_COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.UP_DOWN_COUNTER;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.TEMPORALITY_CUMULATIVE;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.TEMPORALITY_DELTA;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.TEMPORALITY_UNSPECIFIED;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.aggregationTemporality;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.isCumulative;
import static datadog.trace.core.otlp.metrics.OtlpMetricsTemporality.temporality;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class OtlpMetricsTemporalityTest {

  @Test
  void deltaPreferenceMakesEligibleTypesDelta() {
    assertEquals(TEMPORALITY_DELTA, temporality(DELTA, HISTOGRAM));
    assertEquals(TEMPORALITY_DELTA, temporality(DELTA, COUNTER));
    assertEquals(TEMPORALITY_DELTA, temporality(DELTA, OBSERVABLE_COUNTER));
  }

  @Test
  void deltaPreferenceKeepsIneligibleTypesCumulative() {
    assertEquals(TEMPORALITY_CUMULATIVE, temporality(DELTA, GAUGE));
  }

  @Test
  void lowMemoryPreferenceMakesEligibleTypesDelta() {
    assertEquals(TEMPORALITY_DELTA, temporality(LOWMEMORY, HISTOGRAM));
    assertEquals(TEMPORALITY_DELTA, temporality(LOWMEMORY, COUNTER));
  }

  @Test
  void lowMemoryPreferenceKeepsObservableCounterCumulative() {
    assertEquals(TEMPORALITY_CUMULATIVE, temporality(LOWMEMORY, OBSERVABLE_COUNTER));
  }

  @Test
  void cumulativePreferenceIsAlwaysCumulative() {
    assertEquals(TEMPORALITY_CUMULATIVE, temporality(CUMULATIVE, COUNTER));
  }

  @Test
  void isCumulativeFollowsTheDefaultDeltaPreference() {
    assertFalse(isCumulative(COUNTER, false));
    assertFalse(isCumulative(OBSERVABLE_COUNTER, false));
    assertFalse(isCumulative(HISTOGRAM, false));
    assertTrue(isCumulative(UP_DOWN_COUNTER, false));
    assertTrue(isCumulative(OBSERVABLE_UP_DOWN_COUNTER, false));
    // gauges have no temporality
    assertFalse(isCumulative(GAUGE, false));
    assertFalse(isCumulative(OBSERVABLE_GAUGE, false));
  }

  @Test
  void aggregationTemporalityFollowsTheDefaultDeltaPreference() {
    assertEquals(TEMPORALITY_DELTA, aggregationTemporality(COUNTER, false));
    assertEquals(TEMPORALITY_DELTA, aggregationTemporality(OBSERVABLE_COUNTER, false));
    assertEquals(TEMPORALITY_DELTA, aggregationTemporality(HISTOGRAM, false));
    assertEquals(TEMPORALITY_CUMULATIVE, aggregationTemporality(UP_DOWN_COUNTER, false));
    assertEquals(TEMPORALITY_CUMULATIVE, aggregationTemporality(OBSERVABLE_UP_DOWN_COUNTER, false));
    assertEquals(TEMPORALITY_UNSPECIFIED, aggregationTemporality(GAUGE, false));
    assertEquals(TEMPORALITY_UNSPECIFIED, aggregationTemporality(OBSERVABLE_GAUGE, false));
  }

  @Test
  void forcedHistogramDeltaOnlyAffectsHistograms() {
    assertEquals(TEMPORALITY_DELTA, aggregationTemporality(HISTOGRAM, true));
    assertEquals(TEMPORALITY_CUMULATIVE, aggregationTemporality(UP_DOWN_COUNTER, true));
    assertEquals(TEMPORALITY_UNSPECIFIED, aggregationTemporality(GAUGE, true));
  }
}
