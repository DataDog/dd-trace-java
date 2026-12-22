package com.datadog.profiling.otel.proto.dictionary;

import com.datadog.profiling.otel.LongKeyIntMap;
import java.util.ArrayList;
import java.util.List;

/**
 * Link deduplication table for OTLP profiles. Index 0 is reserved for the null/unset link. A link
 * connects a profile sample to a trace span for correlation.
 */
public final class LinkTable {

  /** Link entry stored in the table. */
  public static final class LinkEntry {
    public final byte[] traceId;
    public final byte[] spanId;

    LinkEntry(byte[] traceId, byte[] spanId) {
      this.traceId = traceId;
      this.spanId = spanId;
    }
  }

  private static final byte[] EMPTY_TRACE_ID = new byte[16];
  private static final byte[] EMPTY_SPAN_ID = new byte[8];

  private final List<LinkEntry> links;
  private final LongKeyIntMap linkToIndex;

  public LinkTable() {
    links = new ArrayList<>();
    linkToIndex = new LongKeyIntMap(16);
    // Index 0 is reserved for null/unset link
    links.add(new LinkEntry(EMPTY_TRACE_ID, EMPTY_SPAN_ID));
  }

  /** Interns a link keyed on the low 64 bits of the trace id plus the span id. */
  public int intern(long traceIdLow, long spanId) {
    if (traceIdLow == 0 && spanId == 0) {
      return 0;
    }

    int cached = linkToIndex.get3(0, traceIdLow, spanId);
    if (cached != -1) return cached;

    // Cache miss — allocate byte arrays only once per unique link
    byte[] traceIdBytes = new byte[16];
    long tmp = traceIdLow;
    for (int i = 15; i >= 8; i--) {
      traceIdBytes[i] = (byte) (tmp & 0xFF);
      tmp >>>= 8;
    }

    byte[] spanIdBytes = new byte[8];
    tmp = spanId;
    for (int i = 7; i >= 0; i--) {
      spanIdBytes[i] = (byte) (tmp & 0xFF);
      tmp >>>= 8;
    }

    int index = links.size();
    links.add(new LinkEntry(traceIdBytes, spanIdBytes));
    linkToIndex.put3(0, traceIdLow, spanId, index);
    return index;
  }

  public LinkEntry get(int index) {
    return links.get(index);
  }

  public int size() {
    return links.size();
  }

  /** Resets the table to its initial state with only the null link at index 0. */
  public void reset() {
    links.clear();
    linkToIndex.clear();
    links.add(new LinkEntry(EMPTY_TRACE_ID, EMPTY_SPAN_ID));
  }
}
