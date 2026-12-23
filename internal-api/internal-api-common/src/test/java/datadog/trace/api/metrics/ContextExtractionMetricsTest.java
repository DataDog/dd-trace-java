package datadog.trace.api.metrics;

import static datadog.trace.api.TracePropagationStyle.B3MULTI;
import static datadog.trace.api.TracePropagationStyle.BAGGAGE;
import static datadog.trace.api.TracePropagationStyle.DATADOG;
import static datadog.trace.api.TracePropagationStyle.TRACECONTEXT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ContextExtractionMetricsTest {

  private final ContextExtractionMetrics metrics = ContextExtractionMetrics.getInstance();

  @BeforeEach
  void resetDeltas() {
    drain();
  }

  /** Reads every counter since the last read, keyed by "name tag". */
  private Map<String, Long> drain() {
    Map<String, Long> counts = new HashMap<>();
    for (TaggedCounter counter : metrics.getTaggedCounters()) {
      counts.put(counter.getName() + " " + counter.getTag(), counter.getValueAndReset());
    }
    return counts;
  }

  @Test
  void countsEachOutcomePerMeasuredStyle() {
    metrics.onExtracted(DATADOG);
    metrics.onExtracted(DATADOG);
    metrics.onExtracted(TRACECONTEXT);
    metrics.onMissing(DATADOG);
    metrics.onMissing(TRACECONTEXT);
    metrics.onMalformed(TRACECONTEXT);
    metrics.onMismatch(TRACECONTEXT);
    metrics.onNewSegment();
    metrics.onContinuedSegment();
    metrics.onContinuedSegment();

    Map<String, Long> counts = drain();
    assertEquals(10, counts.size());
    assertEquals(2, counts.get("context_header_style.extracted header_style:datadog"));
    assertEquals(1, counts.get("context_header_style.extracted header_style:tracecontext"));
    assertEquals(1, counts.get("context_header_style.missing header_style:datadog"));
    assertEquals(1, counts.get("context_header_style.missing header_style:tracecontext"));
    assertEquals(0, counts.get("context_header_style.malformed header_style:datadog"));
    assertEquals(1, counts.get("context_header_style.malformed header_style:tracecontext"));
    assertEquals(0, counts.get("context_header_style.mismatch header_style:datadog"));
    assertEquals(1, counts.get("context_header_style.mismatch header_style:tracecontext"));
    assertEquals(1, counts.get("trace_segments_created new_continued:new"));
    assertEquals(2, counts.get("trace_segments_created new_continued:continued"));
  }

  @Test
  void ignoresStylesThatAreNotMeasured() {
    assertTrue(ContextExtractionMetrics.isMeasured(DATADOG));
    assertTrue(ContextExtractionMetrics.isMeasured(TRACECONTEXT));
    assertFalse(ContextExtractionMetrics.isMeasured(B3MULTI));
    assertFalse(ContextExtractionMetrics.isMeasured(BAGGAGE));

    metrics.onExtracted(B3MULTI);
    metrics.onMissing(BAGGAGE);
    metrics.onMalformed(B3MULTI);
    metrics.onMismatch(BAGGAGE);

    for (long count : drain().values()) {
      assertEquals(0, count);
    }
  }
}
