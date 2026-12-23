package datadog.trace.api.metrics;

import static datadog.trace.api.TracePropagationStyle.DATADOG;
import static datadog.trace.api.TracePropagationStyle.TRACECONTEXT;

import datadog.trace.api.TracePropagationStyle;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * Telemetry counters for what happened when the tracer extracted incoming trace context, per header
 * style (Datadog and W3C trace context only), and for how local root spans start. They measure
 * broken traces caused by dropped incoming context.
 *
 * <p>All counters are pre-created, so recording is a single atomic increment with no allocation.
 */
public final class ContextExtractionMetrics {
  private static final ContextExtractionMetrics INSTANCE = new ContextExtractionMetrics();

  private static final String EXTRACTED = "context_header_style.extracted";
  private static final String MISSING = "context_header_style.missing";
  private static final String MALFORMED = "context_header_style.malformed";
  private static final String MISMATCH = "context_header_style.mismatch";
  private static final String SEGMENTS_CREATED = "trace_segments_created";

  // Indexed by style: 0 for Datadog, 1 for trace context
  private final TaggedCounter[] extracted = styleCounters(EXTRACTED);
  private final TaggedCounter[] missing = styleCounters(MISSING);
  private final TaggedCounter[] malformed = styleCounters(MALFORMED);
  private final TaggedCounter[] mismatch = styleCounters(MISMATCH);
  private final TaggedCounter newSegments =
      new TaggedCounter(SEGMENTS_CREATED, "new_continued:new");
  private final TaggedCounter continuedSegments =
      new TaggedCounter(SEGMENTS_CREATED, "new_continued:continued");
  private final Collection<TaggedCounter> taggedCounters;

  public static ContextExtractionMetrics getInstance() {
    return INSTANCE;
  }

  private ContextExtractionMetrics() {
    List<TaggedCounter> counters = new ArrayList<>(10);
    for (TaggedCounter[] group : new TaggedCounter[][] {extracted, missing, malformed, mismatch}) {
      Collections.addAll(counters, group);
    }
    counters.add(this.newSegments);
    counters.add(this.continuedSegments);
    this.taggedCounters = Collections.unmodifiableList(counters);
  }

  private static TaggedCounter[] styleCounters(String name) {
    return new TaggedCounter[] {
      new TaggedCounter(name, "header_style:datadog"),
      new TaggedCounter(name, "header_style:tracecontext")
    };
  }

  /** The counter index of a style, or {@code -1} for the styles that are not measured. */
  private static int index(TracePropagationStyle style) {
    if (style == DATADOG) {
      return 0;
    }
    return style == TRACECONTEXT ? 1 : -1;
  }

  /** Whether extraction outcomes of this style are counted. */
  public static boolean isMeasured(TracePropagationStyle style) {
    return index(style) >= 0;
  }

  /** The style yielded a context. */
  public void onExtracted(TracePropagationStyle style) {
    increment(this.extracted, style);
  }

  /** The style had no header at all. */
  public void onMissing(TracePropagationStyle style) {
    increment(this.missing, style);
  }

  /** The style's header was present but invalid. */
  public void onMalformed(TracePropagationStyle style) {
    increment(this.malformed, style);
  }

  /**
   * The style carried another trace than the context extracted first, so its context is dropped.
   */
  public void onMismatch(TracePropagationStyle style) {
    increment(this.mismatch, style);
  }

  /** A local root span started a trace with no distributed parent. */
  public void onNewSegment() {
    this.newSegments.add(1);
  }

  /** A local root span continues a trace from an extracted remote context. */
  public void onContinuedSegment() {
    this.continuedSegments.add(1);
  }

  private static void increment(TaggedCounter[] counters, TracePropagationStyle style) {
    int index = index(style);
    if (index >= 0) {
      counters[index].add(1);
    }
  }

  public Collection<TaggedCounter> getTaggedCounters() {
    return this.taggedCounters;
  }
}
