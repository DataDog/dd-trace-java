package datadog.trace.core.propagation;

import static datadog.trace.bootstrap.instrumentation.api.ContextVisitors.stringValuesMap;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.api.Config;
import datadog.trace.api.telemetry.CoreMetricCollector;
import datadog.trace.api.telemetry.CoreMetricCollector.CoreMetric;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.TagContext;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Context extraction telemetry: what each header style yielded, and how local roots start. */
class ContextExtractionTelemetryTest {
  private static final String DD_TRACE_ID = "123456789";
  private static final String W3C_SAME_TRACE_ID = "000000000000000000000000075bcd15";
  private static final String W3C_OTHER_TRACE_ID = "0000000000000000000000000000002a";
  private static final String SPAN_ID = "00f067aa0ba902b7";

  private HttpCodec.Extractor extractor;

  @BeforeEach
  void setup() {
    extractor = AbstractHttpExtractorTest.buildExtractor(HttpCodec::createExtractor);
    drain();
  }

  @AfterEach
  void cleanup() {
    extractor.cleanup();
  }

  @Test
  void countsEachStylesOutcomeOncePerExtraction() {
    // Datadog extracted, trace context missing
    extract("x-datadog-trace-id", DD_TRACE_ID, "x-datadog-parent-id", "1");
    // Datadog missing, trace context extracted
    extract("traceparent", "00-" + W3C_SAME_TRACE_ID + "-" + SPAN_ID + "-01");
    // Datadog malformed, trace context malformed
    extract("x-datadog-trace-id", "not-a-number", "traceparent", "00-xyz");
    // Nothing: both missing
    extract("unrelated", "header");
    // Datadog and trace context carry different traces: the trace context is dropped
    extract(
        "x-datadog-trace-id",
        DD_TRACE_ID,
        "x-datadog-parent-id",
        "1",
        "traceparent",
        "00-" + W3C_OTHER_TRACE_ID + "-" + SPAN_ID + "-01");
    // Datadog and trace context carry the same trace: nothing is dropped
    extract(
        "x-datadog-trace-id",
        "123456789",
        "x-datadog-parent-id",
        "1",
        "traceparent",
        "00-000000000000000000000000075bcd15-" + SPAN_ID + "-01");

    Map<String, Long> counts = drain();

    assertEquals(3L, (long) counts.get("context_header_style.extracted|header_style:datadog"));
    assertEquals(3L, (long) counts.get("context_header_style.extracted|header_style:tracecontext"));
    assertEquals(2L, (long) counts.get("context_header_style.missing|header_style:datadog"));
    assertEquals(2L, (long) counts.get("context_header_style.missing|header_style:tracecontext"));
    assertEquals(1L, (long) counts.get("context_header_style.malformed|header_style:datadog"));
    assertEquals(1L, (long) counts.get("context_header_style.malformed|header_style:tracecontext"));
    assertEquals(1L, (long) counts.get("context_header_style.mismatch|header_style:tracecontext"));
    assertEquals(null, counts.get("context_header_style.mismatch|header_style:datadog"));
  }

  @Test
  void countsNewAndContinuedTraceSegments() {
    CoreTracer tracer = CoreTracer.builder().writer(new ListWriter()).build();
    try {
      tracer.buildSpan("test", "new").start().finish();
      // A baggage-only (tag) context has no distributed parent
      tracer.buildSpan("test", "baggage-only").asChildOf(new TagContext()).start().finish();
      // The tracer needs a context extracted with its own trace config
      extractor.cleanup();
      extractor = HttpCodec.createExtractor(Config.get(), tracer::captureTraceConfig);
      TagContext remote = extract("x-datadog-trace-id", DD_TRACE_ID, "x-datadog-parent-id", "1");
      AgentSpan continued = tracer.buildSpan("test", "continued").asChildOf(remote).start();
      // A child of a local span is not a local root
      tracer.buildSpan("test", "child").asChildOf(continued.spanContext()).start().finish();
      continued.finish();

      Map<String, Long> counts = drain();

      assertEquals(2L, (long) counts.get("trace_segments_created|new_continued:new"));
      assertEquals(1L, (long) counts.get("trace_segments_created|new_continued:continued"));
    } finally {
      tracer.close();
    }
  }

  private TagContext extract(String... headers) {
    Map<String, String> carrier = new HashMap<>();
    for (int i = 0; i < headers.length; i += 2) {
      carrier.put(headers[i], headers[i + 1]);
    }
    return extractor.extract(carrier, stringValuesMap());
  }

  /** Drains the telemetry counters, keyed by {@code name|tag}. */
  private static Map<String, Long> drain() {
    CoreMetricCollector collector = CoreMetricCollector.getInstance();
    collector.prepareMetrics();
    Map<String, Long> counts = new HashMap<>();
    for (CoreMetric metric : collector.drain()) {
      counts.merge(
          metric.metricName + "|" + metric.tags.get(0), metric.value.longValue(), Long::sum);
    }
    return counts;
  }
}
