package datadog.trace.bootstrap.instrumentation.api;

import datadog.trace.api.TagMap;

/**
 * Access to a live span's tags, and the few span-level fields that aren't yet tags, for a {@link
 * TagContributor} or {@link TagExtractor}. Tag writes use the span's interception rules, and a null
 * value removes the tag; {@link datadog.trace.api.TagStore} provides raw storage access instead.
 * Unlike OpenTelemetry's {@code SpanData}, it is not a snapshot: writes go to the live span.
 *
 * <p>{@link AgentSpan#setTagsFrom} may supply an instance that holds the span's tag lock for the
 * whole callback. Use that instance only during the callback, and don't retain it.
 */
public interface SpanData {
  SpanData setTag(String key, Object value);

  SpanData setTag(String key, String value);

  SpanData setTag(String key, CharSequence value);

  SpanData setTag(String key, boolean value);

  SpanData setTag(String key, int value);

  SpanData setTag(String key, long value);

  SpanData setTag(String key, float value);

  SpanData setTag(String key, double value);

  /**
   * Sets a known tag by its {@code KnownTags.*_ID}; an id that names no known tag is ignored.
   */
  SpanData setTag(long tagId, Object value);

  SpanData setTag(long tagId, String value);

  SpanData setTag(long tagId, CharSequence value);

  SpanData setTag(long tagId, boolean value);

  SpanData setTag(long tagId, int value);

  SpanData setTag(long tagId, long value);

  SpanData setTag(long tagId, float value);

  SpanData setTag(long tagId, double value);

  /**
   * A null entry leaves the tags unchanged.
   */
  SpanData setTag(TagMap.EntryReader entry);

  Object getTag(String key);

  SpanData setResourceName(CharSequence resourceName);

  SpanData setError(boolean error);

  SpanData setMeasured(boolean measured);
}
