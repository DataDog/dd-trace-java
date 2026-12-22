package datadog.trace.bootstrap.instrumentation.decorator;

import datadog.trace.api.KnownTagCodec;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.TagContributor;
import datadog.trace.bootstrap.instrumentation.api.TagExtractor;

/**
 * An {@link AgentSpan} to mock in tests whose id-keyed {@code setTag}, {@code getTag} and {@code
 * setMetric} overloads are {@code final} and delegate to the name-keyed ones. A mock cannot
 * override a final method, so it never sees the id-keyed call: tests keep expecting (and stubbing)
 * the name-keyed call whether the code under test uses a tag's name or its {@code KnownTags} id.
 */
public abstract class NameKeyedAgentSpan implements AgentSpan {
  @Override
  public final <T> AgentSpan setTagsFrom(T source, TagExtractor<T> extractor) {
    return AgentSpan.super.setTagsFrom(source, extractor);
  }

  @Override
  public final AgentSpan setTagsFrom(TagContributor contributor) {
    return AgentSpan.super.setTagsFrom(contributor);
  }

  @Override
  public final AgentSpan setTag(long tagId, boolean value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  @Override
  public final AgentSpan setTag(long tagId, int value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  @Override
  public final AgentSpan setTag(long tagId, long value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  @Override
  public final AgentSpan setTag(long tagId, float value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  @Override
  public final AgentSpan setTag(long tagId, double value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  @Override
  public final AgentSpan setTag(long tagId, String value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  @Override
  public final AgentSpan setTag(long tagId, CharSequence value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  @Override
  public final AgentSpan setTag(long tagId, Object value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  @Override
  public final Object getTag(long tagId) {
    String name = KnownTagCodec.nameOf(tagId);
    return name == null ? null : getTag(name);
  }

  @Override
  public final AgentSpan setMetric(long tagId, int value) {
    String name = KnownTagCodec.nameOf(tagId);
    return name == null ? this : setMetric(name, value);
  }

  @Override
  public final AgentSpan setMetric(long tagId, long value) {
    String name = KnownTagCodec.nameOf(tagId);
    return name == null ? this : setMetric(name, value);
  }

  @Override
  public final AgentSpan setMetric(long tagId, float value) {
    String name = KnownTagCodec.nameOf(tagId);
    return name == null ? this : setMetric(name, value);
  }

  @Override
  public final AgentSpan setMetric(long tagId, double value) {
    String name = KnownTagCodec.nameOf(tagId);
    return name == null ? this : setMetric(name, value);
  }
}
