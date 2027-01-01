package datadog.trace.core.otlp.metrics;

import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.GAUGE;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.HISTOGRAM;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.OBSERVABLE_COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.OBSERVABLE_UP_DOWN_COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.UP_DOWN_COUNTER;
import static java.util.Arrays.asList;
import static java.util.Collections.unmodifiableList;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.WireFormat;
import datadog.json.JsonMapper;
import datadog.trace.api.time.TimeSource;
import datadog.trace.bootstrap.otel.common.OtelInstrumentationScope;
import datadog.trace.bootstrap.otel.metrics.OtelInstrumentDescriptor;
import datadog.trace.bootstrap.otel.metrics.OtelInstrumentType;
import datadog.trace.bootstrap.otlp.metrics.OtlpHistogramPoint;
import datadog.trace.bootstrap.otlp.metrics.OtlpLongPoint;
import datadog.trace.bootstrap.otlp.metrics.OtlpMetricsVisitor;
import datadog.trace.bootstrap.otlp.metrics.OtlpScopedMetricsVisitor;
import datadog.trace.core.otlp.common.OtlpPayload;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Test helpers to check the {@code start_time_unix_nano} of exported data points: a registry with
 * one data point per instrument type (each metric is named after its type), and collectors that map
 * each instrument type to the start time of its data point. Gauges have no start time, so they map
 * to {@code null}.
 */
final class OtlpStartTimes {
  private OtlpStartTimes() {}

  /** The instrument types recorded by {@link #ONE_POINT_PER_TYPE}. */
  static final List<OtelInstrumentType> TYPES =
      unmodifiableList(
          asList(
              COUNTER,
              OBSERVABLE_COUNTER,
              HISTOGRAM,
              UP_DOWN_COUNTER,
              OBSERVABLE_UP_DOWN_COUNTER,
              GAUGE));

  /**
   * Records one data point for every type in {@link #TYPES}; each metric is named after its type.
   */
  static final Consumer<OtlpMetricsVisitor> ONE_POINT_PER_TYPE =
      visitor -> {
        OtlpScopedMetricsVisitor scoped =
            visitor.visitScopedMetrics(new OtelInstrumentationScope("io.test", null, null));
        for (OtelInstrumentType type : TYPES) {
          scoped
              .visitMetric(new OtelInstrumentDescriptor(type.name(), type, true, null, null))
              .visitDataPoint(
                  type == HISTOGRAM
                      ? new OtlpHistogramPoint(1, asList(10.0), asList(1.0, 0.0), 5.0, 5.0, 5.0)
                      : new OtlpLongPoint(1));
        }
      };

  /** Collects {@link #ONE_POINT_PER_TYPE} and returns the start time of each type's data point. */
  interface StartTimesCollector {
    /** Collects since the previous collection. */
    Map<OtelInstrumentType, Long> collect() throws IOException;

    /** Collects over an explicit time window. */
    Map<OtelInstrumentType, Long> collect(long startNanos, long endNanos) throws IOException;
  }

  /** The OTLP encodings, so a test can run once per encoding. */
  enum Encoding {
    PROTO {
      @Override
      StartTimesCollector newCollector(TimeSource timeSource, boolean forceHistogramDelta) {
        OtlpMetricsProtoCollector collector =
            new OtlpMetricsProtoCollector(timeSource, forceHistogramDelta);
        return new StartTimesCollector() {
          @Override
          public Map<OtelInstrumentType, Long> collect() throws IOException {
            return protoStartTimes(collector.collectMetrics(ONE_POINT_PER_TYPE));
          }

          @Override
          public Map<OtelInstrumentType, Long> collect(long startNanos, long endNanos)
              throws IOException {
            return protoStartTimes(
                collector.collectMetrics(ONE_POINT_PER_TYPE, startNanos, endNanos));
          }
        };
      }
    },
    JSON {
      @Override
      StartTimesCollector newCollector(TimeSource timeSource, boolean forceHistogramDelta) {
        OtlpMetricsJsonCollector collector =
            new OtlpMetricsJsonCollector(timeSource, forceHistogramDelta);
        return new StartTimesCollector() {
          @Override
          public Map<OtelInstrumentType, Long> collect() throws IOException {
            return jsonStartTimes(collector.collectMetrics(ONE_POINT_PER_TYPE));
          }

          @Override
          public Map<OtelInstrumentType, Long> collect(long startNanos, long endNanos)
              throws IOException {
            return jsonStartTimes(
                collector.collectMetrics(ONE_POINT_PER_TYPE, startNanos, endNanos));
          }
        };
      }
    };

    /** Creates a collector of this encoding; the time source's current time is its start time. */
    abstract StartTimesCollector newCollector(TimeSource timeSource, boolean forceHistogramDelta);
  }

  /** Decodes a protobuf payload into a map of instrument type to data point start time. */
  private static Map<OtelInstrumentType, Long> protoStartTimes(OtlpPayload payload)
      throws IOException {
    Map<OtelInstrumentType, Long> startTimes = new EnumMap<>(OtelInstrumentType.class);
    CodedInputStream metricsData = CodedInputStream.newInstance(payload.getContent());
    while (!metricsData.isAtEnd()) {
      int tag = metricsData.readTag();
      if (WireFormat.getTagFieldNumber(tag) != 1) { // MetricsData.resource_metrics
        metricsData.skipField(tag);
        continue;
      }
      CodedInputStream resourceMetrics = metricsData.readBytes().newCodedInput();
      while (!resourceMetrics.isAtEnd()) {
        int rmTag = resourceMetrics.readTag();
        if (WireFormat.getTagFieldNumber(rmTag) != 2) { // ResourceMetrics.scope_metrics
          resourceMetrics.skipField(rmTag);
          continue;
        }
        CodedInputStream scopeMetrics = resourceMetrics.readBytes().newCodedInput();
        while (!scopeMetrics.isAtEnd()) {
          int smTag = scopeMetrics.readTag();
          if (WireFormat.getTagFieldNumber(smTag) != 2) { // ScopeMetrics.metrics
            scopeMetrics.skipField(smTag);
            continue;
          }
          readMetric(scopeMetrics.readBytes().newCodedInput(), startTimes);
        }
      }
    }
    return startTimes;
  }

  private static void readMetric(CodedInputStream metric, Map<OtelInstrumentType, Long> startTimes)
      throws IOException {
    String name = null;
    Long startTime = null;
    while (!metric.isAtEnd()) {
      int tag = metric.readTag();
      switch (WireFormat.getTagFieldNumber(tag)) {
        case 1: // name
          name = metric.readString();
          break;
        case 5: // gauge
        case 7: // sum
        case 9: // histogram
          startTime = readFirstDataPointStartTime(metric.readBytes().newCodedInput());
          break;
        default:
          metric.skipField(tag);
      }
    }
    startTimes.put(OtelInstrumentType.valueOf(name), startTime);
  }

  private static Long readFirstDataPointStartTime(CodedInputStream data) throws IOException {
    while (!data.isAtEnd()) {
      int tag = data.readTag();
      if (WireFormat.getTagFieldNumber(tag) != 1) { // data_points
        data.skipField(tag);
        continue;
      }
      CodedInputStream dataPoint = data.readBytes().newCodedInput();
      while (!dataPoint.isAtEnd()) {
        int dpTag = dataPoint.readTag();
        if (WireFormat.getTagFieldNumber(dpTag) == 2) { // start_time_unix_nano
          return dataPoint.readFixed64();
        }
        dataPoint.skipField(dpTag);
      }
      return null;
    }
    return null;
  }

  /** Decodes a JSON payload into a map of instrument type to data point start time. */
  @SuppressWarnings("unchecked")
  private static Map<OtelInstrumentType, Long> jsonStartTimes(OtlpPayload payload)
      throws IOException {
    ByteBuffer content = payload.getContent();
    byte[] bytes = new byte[content.remaining()];
    content.get(bytes);
    Map<String, Object> root = JsonMapper.fromJsonToMap(new String(bytes, StandardCharsets.UTF_8));

    Map<OtelInstrumentType, Long> startTimes = new EnumMap<>(OtelInstrumentType.class);
    for (Object resourceMetric : (List<Object>) root.get("resourceMetrics")) {
      for (Object scopeMetric :
          (List<Object>) ((Map<String, Object>) resourceMetric).get("scopeMetrics")) {
        for (Object m : (List<Object>) ((Map<String, Object>) scopeMetric).get("metrics")) {
          Map<String, Object> metric = (Map<String, Object>) m;
          Map<String, Object> data = null;
          for (String key : asList("gauge", "sum", "histogram")) {
            if (metric.containsKey(key)) {
              data = (Map<String, Object>) metric.get(key);
            }
          }
          Map<String, Object> dataPoint =
              (Map<String, Object>) ((List<Object>) data.get("dataPoints")).get(0);
          Object startTime = dataPoint.get("startTimeUnixNano");
          startTimes.put(
              OtelInstrumentType.valueOf((String) metric.get("name")),
              startTime == null ? null : Long.parseLong((String) startTime));
        }
      }
    }
    return startTimes;
  }
}
