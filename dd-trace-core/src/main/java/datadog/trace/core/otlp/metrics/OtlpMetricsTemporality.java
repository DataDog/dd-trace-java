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

  static final int TEMPORALITY_DELTA = 1;
  static final int TEMPORALITY_CUMULATIVE = 2;

  /** The temporality preference, read on first use since it is a runtime setting. */
  private static volatile OtlpConfig.Temporality preference;

  static int counterTemporality() {
    return temporality(preference(), COUNTER);
  }

  static int observableCounterTemporality() {
    return temporality(preference(), OBSERVABLE_COUNTER);
  }

  static int histogramTemporality() {
    return temporality(preference(), HISTOGRAM);
  }

  private static OtlpConfig.Temporality preference() {
    OtlpConfig.Temporality preference = OtlpMetricsTemporality.preference;
    if (preference == null) {
      preference = Config.get().getOtlpMetricsConfig().temporalityPreference();
      OtlpMetricsTemporality.preference = preference;
    }
    return preference;
  }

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
}
