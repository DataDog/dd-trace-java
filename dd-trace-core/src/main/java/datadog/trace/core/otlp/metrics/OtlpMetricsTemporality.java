package datadog.trace.core.otlp.metrics;

import static datadog.trace.api.config.OtlpConfig.Temporality.DELTA;
import static datadog.trace.api.config.OtlpConfig.Temporality.LOWMEMORY;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.HISTOGRAM;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.OBSERVABLE_COUNTER;

import datadog.trace.api.Config;
import datadog.trace.api.config.OtlpConfig;
import datadog.trace.bootstrap.otel.metrics.OtelInstrumentType;

/** Maps instrument types to OTLP's {@code AggregationTemporality} enum values. */
final class OtlpMetricsTemporality {
  private OtlpMetricsTemporality() {}

  static final int TEMPORALITY_UNSPECIFIED = 0;
  static final int TEMPORALITY_DELTA = 1;
  static final int TEMPORALITY_CUMULATIVE = 2;

  private static final OtlpConfig.Temporality PREFERENCE =
      Config.get().getOtlpMetricsTemporalityPreference();

  static final int COUNTER_TEMPORALITY = temporality(PREFERENCE, COUNTER);
  static final int OBSERVABLE_COUNTER_TEMPORALITY = temporality(PREFERENCE, OBSERVABLE_COUNTER);
  static final int HISTOGRAM_TEMPORALITY = temporality(PREFERENCE, HISTOGRAM);

  static int temporality(OtlpConfig.Temporality preference, OtelInstrumentType type) {
    if (preference == DELTA) {
      // gauges and up/down counters stay as cumulative
      if (type == HISTOGRAM || type == COUNTER || type == OBSERVABLE_COUNTER) {
        return TEMPORALITY_DELTA;
      }
    } else if (preference == LOWMEMORY) {
      // observable counters, gauges, and up/down counters stay as cumulative
      if (type == HISTOGRAM || type == COUNTER) {
        return TEMPORALITY_DELTA;
      }
    }
    return TEMPORALITY_CUMULATIVE;
  }

  /**
   * Returns the OTLP {@code AggregationTemporality} that data points of the given instrument type
   * are exported with, using the configured preference: {@link #TEMPORALITY_UNSPECIFIED} for
   * gauges, which have no temporality. When {@code forceHistogramDelta} is {@code true}, histograms
   * are always DELTA (for sources whose data points are inherently per-interval deltas).
   *
   * <p>This is the single source of the temporality written on each metric and of the start time
   * chosen for its data points, so the two can't disagree.
   */
  static int aggregationTemporality(OtelInstrumentType type, boolean forceHistogramDelta) {
    switch (type) {
      case COUNTER:
        return COUNTER_TEMPORALITY;
      case OBSERVABLE_COUNTER:
        return OBSERVABLE_COUNTER_TEMPORALITY;
      case HISTOGRAM:
        return forceHistogramDelta ? TEMPORALITY_DELTA : HISTOGRAM_TEMPORALITY;
      case UP_DOWN_COUNTER:
      case OBSERVABLE_UP_DOWN_COUNTER:
        // up/down counters are always cumulative
        return TEMPORALITY_CUMULATIVE;
      default:
        // gauges have no aggregation temporality
        return TEMPORALITY_UNSPECIFIED;
    }
  }

  /**
   * Returns {@code true} if data points of the given instrument type are exported with CUMULATIVE
   * temporality. See {@link #aggregationTemporality(OtelInstrumentType, boolean)}.
   */
  static boolean isCumulative(OtelInstrumentType type, boolean forceHistogramDelta) {
    return aggregationTemporality(type, forceHistogramDelta) == TEMPORALITY_CUMULATIVE;
  }
}
