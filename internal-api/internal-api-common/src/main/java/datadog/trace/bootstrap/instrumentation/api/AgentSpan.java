package datadog.trace.bootstrap.instrumentation.api;

import static datadog.trace.bootstrap.instrumentation.api.InternalContextKeys.SPAN_KEY;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextHandle;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.context.ImplicitContextKeyed;
import datadog.trace.api.DDSpanId;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.KnownTagCodec;
import datadog.trace.api.TagLookup;
import datadog.trace.api.TagMap;
import datadog.trace.api.TraceConfig;
import datadog.trace.api.function.StrategyConsumer;
import datadog.trace.api.gateway.IGSpanInfo;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.interceptor.MutableSpan;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public interface AgentSpan
    extends MutableSpan,
        AppendableSpanLinks,
        ImplicitContextKeyed,
        Context,
        IGSpanInfo,
        WithAgentSpan,
        SpanData {

  /**
   * Extracts the span from the current {@link Context}.
   *
   * @return the current span if existing, {@code null} otherwise.
   */
  static AgentSpan current() {
    return Context.current().get(SPAN_KEY);
  }

  /**
   * Extracts the span from the given {@link ContextHandle}.
   *
   * @param context the context to extract the span from.
   * @return the span if existing, {@code null} otherwise.
   */
  static AgentSpan fromContext(ContextHandle context) {
    return context == null ? null : context.get(SPAN_KEY);
  }

  /**
   * Extracts the span from the given {@link ContextScope}.
   *
   * @param scope the context scope to extract the span from.
   * @return the span if existing, {@code null} otherwise.
   */
  static AgentSpan fromScope(ContextScope scope) {
    return scope == null ? null : scope.context().get(SPAN_KEY);
  }

  /**
   * Creates a span wrapper from a span context.
   *
   * <p>Creating such span will not create a tracing span to complete a local root trace. It gives a
   * span instance based on a span context for span-based API. It is usually used with an extracted
   * span context as parameter to represent a remote span.
   *
   * @param spanContext the span context to get a full-fledged span.
   * @return a span wrapper based on a span context.
   */
  static AgentSpan fromSpanContext(AgentSpanContext spanContext) {
    if (spanContext == null || spanContext == NoopSpanContext.INSTANCE) {
      return NoopSpan.INSTANCE;
    }
    return new ExtractedSpan(spanContext);
  }

  DDTraceId getTraceId();

  long getSpanId();

  /**
   * Checks whether a span is considered valid by having valid trace and span identifiers.
   *
   * @return {@code true} if the span is considered valid, {@code false} otherwise.
   */
  default boolean isValid() {
    return getTraceId() != DDTraceId.ZERO && getSpanId() != DDSpanId.ZERO;
  }

  @Override
  AgentSpan setTag(String key, boolean value);

  AgentSpan setTag(String key, int value);

  AgentSpan setTag(String key, long value);

  AgentSpan setTag(String key, float value);

  AgentSpan setTag(String key, double value);

  @Override
  AgentSpan setTag(String key, String value);

  AgentSpan setTag(String key, CharSequence value);

  AgentSpan setTag(String key, Object value);

  /*
   * Id-keyed setTag family: the caller passes a KnownTags id instead of a name. The default
   * resolves the id to its name and delegates to the String setter, which is correct for every
   * implementation; the core span overrides these to skip the name lookup when storing the tag.
   */
  default AgentSpan setTag(long tagId, boolean value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  default AgentSpan setTag(long tagId, int value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  default AgentSpan setTag(long tagId, long value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  default AgentSpan setTag(long tagId, float value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  default AgentSpan setTag(long tagId, double value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  default AgentSpan setTag(long tagId, String value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  default AgentSpan setTag(long tagId, CharSequence value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  default AgentSpan setTag(long tagId, Object value) {
    return setTag(KnownTagCodec.nameOf(tagId), value);
  }

  /** entry may be null - in which case the tags remained unchanged */
  AgentSpan setTag(TagMap.EntryReader entry);

  AgentSpan setAllTags(Map<String, ?> map);

  /**
   * Sets tags on this span by applying a {@link TagExtractor} to a foreign source — the span-first,
   * product-dev-facing form of {@code extractor.extract(source, this)}. Named {@code setTagsFrom},
   * not {@code setTags}, because {@code source} is not itself a tag value: {@code setTag(name,
   * value)} stores one value, while this derives any number of tags from {@code source}. Kept small
   * so it inlines: each call site then sees the exact extractor type (see {@link
   * datadog.trace.api.function.Strategy}). This is also the seam where the whole extraction can be
   * coarse-locked (one critical section) — an implementer may override to do so.
   */
  @StrategyConsumer
  default <T> AgentSpan setTagsFrom(final T source, final TagExtractor<T> extractor) {
    if (source != null) {
      extractor.extract(source, this);
    }
    return this;
  }

  /**
   * Sets the tags a {@link TagContributor} projects from its own state — the span-first form of
   * {@code contributor.addTo(this)}. Call it with the contributor's concrete type so {@code addTo}
   * devirtualizes and inlines.
   */
  default AgentSpan setTagsFrom(final TagContributor contributor) {
    if (contributor != null) {
      contributor.addTo(this);
    }
    return this;
  }

  @Override
  AgentSpan setTag(String key, Number value);

  @Override
  AgentSpan setMetric(CharSequence key, int value);

  @Override
  AgentSpan setMetric(CharSequence key, long value);

  @Override
  AgentSpan setMetric(CharSequence key, float value);

  @Override
  AgentSpan setMetric(CharSequence key, double value);

  /** metricEntry may be null - in which case the tags remained unchanged */
  AgentSpan setMetric(TagMap.EntryReader metricEntry);

  /**
   * Id-keyed {@code setMetric}: the caller passes a {@code KnownTags} id instead of a name. This
   * and the long, float and double overloads resolve the id to its name and delegate, which is
   * correct for every implementation; the core span overrides them to skip the name lookup. An id
   * with no name, such as {@code 0} for an unregistered tag, sets nothing.
   */
  default AgentSpan setMetric(long tagId, int value) {
    String name = KnownTagCodec.nameOf(tagId);
    return name == null ? this : setMetric(name, value);
  }

  default AgentSpan setMetric(long tagId, long value) {
    String name = KnownTagCodec.nameOf(tagId);
    return name == null ? this : setMetric(name, value);
  }

  default AgentSpan setMetric(long tagId, float value) {
    String name = KnownTagCodec.nameOf(tagId);
    return name == null ? this : setMetric(name, value);
  }

  default AgentSpan setMetric(long tagId, double value) {
    String name = KnownTagCodec.nameOf(tagId);
    return name == null ? this : setMetric(name, value);
  }

  @Override
  AgentSpan setSpanType(final CharSequence type);

  @Override
  TagMap getTags();

  Object getTag(String key);

  /**
   * Bulk {@link #getTag(String)}: each of {@code lookup}'s tags this span holds, as {@code getTag}
   * returns it, in an array parallel to the lookup's names, or null when it holds none of them (the
   * array is allocated on the first hit). This default reads them one by one; the core span reads
   * them all under one acquisition of its tag lock.
   */
  @Nullable
  default Object[] getTags(TagLookup lookup) {
    Object[] out = null;
    for (int i = 0, n = lookup.size(); i < n; i++) {
      out = lookup.put(out, false, i, getTag(lookup.name(i)));
    }
    return out;
  }

  /** {@link #getTags}, as each value's string form. */
  @Nullable
  default String[] getTagsAsStrings(TagLookup lookup) {
    Object[] out = null;
    for (int i = 0, n = lookup.size(); i < n; i++) {
      Object value = getTag(lookup.name(i));
      if (value != null) {
        out = lookup.put(out, true, i, value.toString());
      }
    }
    return (String[]) out;
  }

  /**
   * Id-keyed {@link #getTag(String)}: the caller passes a {@code KnownTags} id instead of a name.
   * The default resolves the id to its name and delegates, which is correct for every
   * implementation; the core span overrides it to skip the name lookup. An id with no name, such as
   * {@code 0} for an unregistered tag, has no tag.
   */
  default Object getTag(long tagId) {
    String name = KnownTagCodec.nameOf(tagId);
    return name == null ? null : getTag(name);
  }

  @Override
  AgentSpan setError(boolean error);

  AgentSpan setError(boolean error, byte priority);

  AgentSpan setMeasured(boolean measured);

  AgentSpan setErrorMessage(String errorMessage);

  AgentSpan addThrowable(Throwable throwable);

  AgentSpan addThrowable(Throwable throwable, byte errorPriority);

  @Override
  AgentSpan getLocalRootSpan();

  boolean isSameTrace(AgentSpan otherSpan);

  AgentSpanContext spanContext();

  String getBaggageItem(String key);

  AgentSpan setBaggageItem(String key, String value);

  AgentSpan setHttpStatusCode(int statusCode);

  short getHttpStatusCode();

  void finish();

  void finish(long finishMicros);

  void finishWithDuration(long durationNanos);

  /** Marks the start of a message pipeline where we want to track end-to-end processing time. */
  void beginEndToEnd();

  /**
   * Marks the end of a message pipeline where the final end-to-end processing time is recorded.
   *
   * <p>Note: this will also finish the span and publish it.
   */
  void finishWithEndToEnd();

  /**
   * Finishes the span but does not publish it. The {@link #publish()} method MUST be called once
   * otherwise the trace will not be reported.
   *
   * @return true if the span was successfully finished, false if it was already finished.
   */
  boolean phasedFinish();

  /**
   * Publish a span that was previously finished by calling {@link #phasedFinish()}. Must be called
   * once and only once per span.
   */
  void publish();

  CharSequence getSpanName();

  void setSpanName(CharSequence spanName);

  /**
   * Deprecated in favor of setResourceName(final CharSequence resourceName, byte priority) or using
   * getResourceNamePriority() for comparisons.
   */
  @Deprecated
  boolean hasResourceName();

  byte getResourceNamePriority();

  @Override
  AgentSpan setResourceName(final CharSequence resourceName);

  /**
   * Implementation note: two calls with the same priority will result in the second resource name
   * being used
   */
  AgentSpan setResourceName(final CharSequence resourceName, byte priority);

  /** RequestContext for the Instrumentation Gateway */
  RequestContext getRequestContext();

  Integer forceSamplingDecision();

  AgentSpan setSamplingPriority(final int newPriority, int samplingMechanism);

  @Nonnull
  TraceConfig traceConfig();

  void addLink(AgentSpanLink link);

  /**
   * Adds an event to the span.
   *
   * @param name The event name.
   * @param attributes The event attributes, with values being {@link String}, {@link Boolean},
   *     {@link Long}, {@link Double}, or a {@link java.util.List} of them.
   */
  void addEvent(String name, Map<String, ?> attributes);

  /**
   * Adds an event to the span.
   *
   * @param name The event name.
   * @param attributes The event attributes, with values being {@link String}, {@link Boolean},
   *     {@link Long}, {@link Double}, or a {@link java.util.List} of them.
   * @param timestamp The event time since the Unix epoch.
   * @param unit The event time unit.
   */
  void addEvent(String name, Map<String, ?> attributes, long timestamp, TimeUnit unit);

  AgentSpan setMetaStruct(final String field, final Object value);

  boolean isOutbound();

  /**
   * Applies a {@link SpanPrototype} as fallback defaults: stamps its span type, constant tags, and
   * integration name only where this span has not already set them. Prototype values are the lowest
   * precedence -- anything explicitly set wins -- so {@code apply} never clobbers, is
   * order-independent, and self-neutralizes once construction has already seeded the same
   * prototype.
   *
   * <p>This is the fill-absent seam through which a prototype's constant initial state is applied
   * at construction (buildSpan/startSpan) -- see {@link #applyOverwriting} for the decorator {@code
   * afterStart} seam, which needs different precedence. Core spans override to route straight to
   * the context, which owns the tag map and will host the eventual fast path (bulk share / identity
   * short-circuit); this default is the best-effort fallback for other span implementations.
   */
  default void apply(@Nonnull final SpanPrototype prototype) {
    if (getSpanType() == null) {
      final CharSequence spanType = prototype.spanType();
      if (spanType != null) {
        setSpanType(spanType);
      }
    }

    // Prototype tags are fallback defaults: only fill keys this span has not already set.
    prototype
        .tags()
        .forEach((tag, value) -> {
          if (getTag(tag) == null) {
            setTag(tag, value);
          }
        });

    // Never-clobber: only stamp the integration name when the context reports none.
    if (spanContext().getIntegrationName() == null) {
      final CharSequence integrationName = prototype.integrationName();
      if (integrationName != null) {
        spanContext().setIntegrationName(integrationName);
      }
    }
  }

  /**
   * Applies a {@link SpanPrototype} unconditionally: stamps its span type, constant tags, and
   * integration name over whatever is already present. This is the decorator {@code afterStart}
   * seam -- a decorator's identity (its component, span kind, span type, integration name) is
   * authoritative and must win over anything set earlier, such as a global tag from {@code DD_TAGS}
   * / {@code DD_TRACE_SPAN_TAGS} seeded onto the span at construction, matching the unconditional
   * {@code setTag}/{@code setSpanType} calls this replaced.
   *
   * <p>Kept separate from {@link #apply}, which is the fill-absent seam for construction-time
   * seeding: the two callers have genuinely different precedence needs, and collapsing them
   * previously let a global tag silently suppress a decorator's own value.
   */
  default void applyOverwriting(@Nonnull final SpanPrototype prototype) {
    final CharSequence spanType = prototype.spanType();
    if (spanType != null) {
      setSpanType(spanType);
    }

    prototype.tags().forEach((tag, value) -> setTag(tag, value));

    final CharSequence integrationName = prototype.integrationName();
    if (integrationName != null) {
      spanContext().setIntegrationName(integrationName);
    }
  }

  default AgentSpan asAgentSpan() {
    return this;
  }

  default void copyPropagationAndBaggage(final AgentSpan source) {
    // no op default
  }

  @Override
  default Context storeInto(@Nonnull Context context) {
    return context == Context.root() ? this : context.with(SPAN_KEY, this);
  }

  @Nullable
  @Override
  default <T> T get(@Nonnull ContextKey<T> key) {
    // noinspection unchecked
    return SPAN_KEY == key ? (T) this : Context.root().get(key);
  }

  @Override
  default <T> Context with(@Nonnull ContextKey<T> key, @Nullable T value) {
    return SPAN_KEY == key ? (Context) value : Context.root().with(SPAN_KEY, this, key, value);
  }

  /**
   * Attaches a context containing just the span to the current execution unit. Use this when you
   * want to temporarily suppress any surrounding custom context during the span's scope.
   *
   * @return a scope to be closed when the span context is invalid.
   */
  @Override
  default ContextScope attach() {
    return Context.super.attach();
  }

  /**
   * Attaches a context combining the span with the current context to the current execution unit.
   * Use this when you want to maintain any surrounding custom context during the span's scope.
   *
   * @return a scope to be closed when the combined context is invalid.
   */
  default ContextScope attachWithContext() {
    return storeInto(Context.current()).attach();
  }

  /**
   * Captures a continuation of just the span so it can be resumed in another execution unit. Use
   * this when you want to temporarily suppress any surrounding custom context during the span's
   * continuation.
   *
   * <p>If async propagation is disabled nothing is captured and a no-op continuation is returned.
   *
   * @return a continuation capturing only this span; no-op continuation if async propagation
   *     disabled
   */
  @Override
  default ContextContinuation capture() {
    return Context.super.capture();
  }

  /**
   * Captures a continuation combining the span with the current context so it can be resumed in
   * another execution unit. Use this when you want to maintain any surrounding custom context
   * during the span's continuation
   *
   * <p>If async propagation is disabled nothing is captured and a no-op continuation is returned.
   *
   * @return a continuation capturing this span and any custom context; no-op continuation if async
   *     propagation disabled
   */
  default ContextContinuation captureWithContext() {
    return storeInto(Context.current()).capture();
  }

  /**
   * Sets the service name without tracking it's source.
   *
   * <p>Note: please use setServiceName(String, CharSequence) instead.
   *
   * @param serviceName the service name.
   * @return the span itself.
   */
  @Override
  @Deprecated
  MutableSpan setServiceName(final String serviceName);

  /**
   * Set the service name specifying the source (origin) of this name
   *
   * @param serviceName the service name
   * @param source the source. Can be typically the name of the integration that overrides the
   *     default name.
   */
  default void setServiceName(@Nonnull String serviceName, @Nonnull CharSequence source) {
    setServiceName(serviceName);
  }
}
