package datadog.trace.core;

import static datadog.trace.api.KnownTags.COMPONENT;
import static datadog.trace.api.KnownTags.DB_INSTANCE;
import static datadog.trace.api.KnownTags.DD_BASE_SERVICE;
import static datadog.trace.api.KnownTags.DD_PEER_SERVICE_SOURCE;
import static datadog.trace.api.KnownTags.HTTP_ENDPOINT;
import static datadog.trace.api.KnownTags.HTTP_METHOD;
import static datadog.trace.api.KnownTags.HTTP_URL;
import static datadog.trace.api.KnownTags.PEER_SERVICE;
import static datadog.trace.api.KnownTags.SPAN_KIND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.trace.api.KnownTagCodec;
import datadog.trace.api.KnownTags;
import datadog.trace.api.TagLookup;
import datadog.trace.api.config.GeneralConfig;
import datadog.trace.api.config.TraceInstrumentationConfig;
import datadog.trace.api.config.TracerConfig;
import datadog.trace.bootstrap.instrumentation.api.SpanPrototype;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.junit.jupiter.api.Test;

/**
 * Derived tags computed detached from their span ({@link DDSpanContext#detachDerivations}), as
 * client-side stats does on its aggregator thread: the same values as reading them from the span,
 * without running any formula on the span.
 */
@WithConfig(key = TracerConfig.TRACE_DENSE_TAGS_ENABLED, value = "true")
@WithConfig(key = TracerConfig.TRACE_PEER_SERVICE_DEFAULTS_ENABLED, value = "true")
@WithConfig(key = TracerConfig.TRACE_PEER_SERVICE_MAPPING, value = "orders-db:orders-renamed")
@WithConfig(key = TraceInstrumentationConfig.TRACE_RESOURCE_RENAMING_ENABLED, value = "true")
@WithConfig(key = GeneralConfig.SERVICE_NAME, value = "checkout")
class DetachedDerivationsForkedTest extends DDCoreJavaSpecification {
  private static final long[] WANTED = {PEER_SERVICE, DD_PEER_SERVICE_SOURCE, HTTP_ENDPOINT};
  private static final TagLookup STORED = TagLookup.of(Tags.PEER_SERVICE, Tags.HTTP_ENDPOINT);

  @Test
  void peerServiceMatchesTheSpanAndRunsNothingOnIt() {
    DDSpan span = start();
    span.setTag(SPAN_KIND, Tags.SPAN_KIND_CLIENT);
    span.setTag(COMPONENT, "java-jdbc");
    span.setTag(DB_INSTANCE, "orders-db");

    // as stats does at publish: before the writer's final pass stores the derived tags
    DetachedDerivations detached = span.detachDerivations(WANTED);
    assertNotNull(detached);
    assertNull(span.unsafeGetStoredTagStrings(STORED, null), "detaching ran no formula");
    span.finish();

    String peerService = detached.getDerivedString(PEER_SERVICE);
    assertEquals("orders-renamed", peerService);
    assertEquals(get(span, PEER_SERVICE), peerService);
    assertEquals(
        get(span, DD_PEER_SERVICE_SOURCE), detached.getDerivedString(DD_PEER_SERVICE_SOURCE));
  }

  @Test
  void endpointMatchesTheSpan() {
    DDSpan span = start();
    span.setTag(SPAN_KIND, Tags.SPAN_KIND_SERVER);
    span.setTag(HTTP_METHOD, "GET");
    span.setTag(HTTP_URL, "http://shop/users/123/orders");

    DetachedDerivations detached = span.detachDerivations(WANTED);
    assertNotNull(detached);
    span.finish();
    String endpoint = detached.getDerivedString(HTTP_ENDPOINT);
    assertNotNull(endpoint);
    assertEquals(get(span, HTTP_ENDPOINT), endpoint);
  }

  @Test
  void anExplicitValueStillWins() {
    DDSpan span = start();
    span.setTag(SPAN_KIND, Tags.SPAN_KIND_CLIENT);
    span.setTag(DB_INSTANCE, "orders-db");
    span.setTag(PEER_SERVICE, "explicit");

    DetachedDerivations detached = span.detachDerivations(WANTED);
    assertNotNull(detached);
    span.finish();
    assertEquals("explicit", detached.getDerivedString(PEER_SERVICE));
    // the explicit write records its own source; the formula, which would say "db.instance", didn't
    // run
    assertEquals(
        get(span, DD_PEER_SERVICE_SOURCE), detached.getDerivedString(DD_PEER_SERVICE_SOURCE));
  }

  @Test
  void aWantedTagNoFormulaProducesIsLeftToTheSpan() {
    DDSpan span = start();
    span.finish();
    assertNull(span.detachDerivations(new long[] {KnownTags.DB_USER}));
  }

  @Test
  void aCaptureSeesNoWriteAfterIt() {
    DDSpan span = start();
    span.setTag(SPAN_KIND, Tags.SPAN_KIND_CLIENT);
    span.setTag(DB_INSTANCE, "orders-db");
    DetachedDerivations detached = span.detachDerivations(WANTED);
    span.setTag(DB_INSTANCE, "other-db");
    span.finish();
    assertEquals("orders-renamed", detached.getDerivedString(PEER_SERVICE));
  }

  @Test
  void aFormulaWithUndeclaredInputsCantRunDetached() {
    SpanPrototype proto =
        SpanPrototype.builder()
            .initInstrumentationName("test")
            .initDerivedTag(DD_BASE_SERVICE, in -> "base:" + in.getString(KnownTags.DB_USER))
            .build();
    DDSpan span = (DDSpan) tracer(true).buildSpan(proto, "op").start();
    span.finish();
    assertNull(span.detachDerivations(new long[] {DD_BASE_SERVICE}));
  }

  @Test
  void derivedTagsOffDetachesNothing() {
    DDSpan span = (DDSpan) tracer(false).buildSpan("test", "op").start();
    span.setTag(SPAN_KIND, Tags.SPAN_KIND_CLIENT);
    span.setTag(DB_INSTANCE, "orders-db");
    span.finish();
    assertNull(span.detachDerivations(WANTED));
  }

  private DDSpan start() {
    return (DDSpan) tracer(true).buildSpan("test", "op").start();
  }

  private CoreTracer tracer(boolean derivedTags) {
    return tracerBuilder().writer(new ListWriter()).derivedTags(derivedTags).build();
  }

  private static Object get(DDSpan span, long tagId) {
    Object value = span.getTag(KnownTagCodec.nameOf(tagId));
    return value == null ? null : value.toString();
  }
}
