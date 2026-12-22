package datadog.trace.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.trace.api.KnownTags;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.common.writer.ListWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code DDSpan.getTag(long)}: reading a known tag by id returns exactly what reading it by name
 * returns, including the tags the span keeps outside its store.
 */
class DDSpanGetTagByIdTest extends DDCoreJavaSpecification {
  private CoreTracer tracer;
  private DDSpan span;

  @BeforeEach
  void setup() {
    tracer = tracerBuilder().writer(new ListWriter()).build();
    span = (DDSpan) tracer.buildSpan("datadog", "fakeOperation").start();
  }

  @AfterEach
  void tearDown() {
    span.finish();
    tracer.close();
  }

  @Test
  void readsATagSetByName() {
    span.setTag("peer.hostname", "db.internal");
    span.setTag("db.command.results.count", 12);

    assertEquals("db.internal", span.getTag(KnownTags.PEER_HOSTNAME));
    assertEquals(12, span.getTag(KnownTags.DB_COMMAND_RESULTS_COUNT));
  }

  @Test
  void readsATagSetById() {
    span.setTag(KnownTags.HTTP_RESEND_COUNT, 2);

    assertEquals(2, span.getTag(KnownTags.HTTP_RESEND_COUNT));
  }

  @Test
  void anAbsentTagIsNull() {
    assertNull(span.getTag(KnownTags.PEER_HOSTNAME));
    assertSameByIdAndName(KnownTags.PEER_HOSTNAME, KnownTags.PEER_HOSTNAME_NAME);
  }

  @Test
  void anUnknownIdIsNull() {
    span.setTag("peer.hostname", "db.internal");

    assertNull(span.getTag(0L));
  }

  @Test
  void httpStatusCodeComesFromTheStatusField() {
    assertNull(span.getTag(KnownTags.HTTP_STATUS_CODE));

    span.setHttpStatusCode(503);

    assertEquals(503, span.getTag(KnownTags.HTTP_STATUS_CODE));
    assertSameByIdAndName(KnownTags.HTTP_STATUS_CODE, KnownTags.HTTP_STATUS_CODE_NAME);
  }

  @Test
  void spanKindComesFromTheCachedKind() {
    span.setTag(Tags.SPAN_KIND, Tags.SPAN_KIND_CLIENT);

    assertEquals(Tags.SPAN_KIND_CLIENT, span.getTag(KnownTags.SPAN_KIND));
    assertSameByIdAndName(KnownTags.SPAN_KIND, KnownTags.SPAN_KIND_NAME);
  }

  @Test
  void aCustomSpanKindComesFromTheStore() {
    span.setTag(Tags.SPAN_KIND, "batch-worker");

    assertEquals("batch-worker", span.getTag(KnownTags.SPAN_KIND));
    assertSameByIdAndName(KnownTags.SPAN_KIND, KnownTags.SPAN_KIND_NAME);
  }

  @Test
  void httpUrlIsReadAsAString() {
    span.setTag(Tags.HTTP_URL, UTF8BytesString.create("https://example.com/orders"));

    Object url = span.getTag(KnownTags.HTTP_URL);
    assertInstanceOf(String.class, url);
    assertEquals("https://example.com/orders", url);
    assertSameByIdAndName(KnownTags.HTTP_URL, KnownTags.HTTP_URL_NAME);
  }

  @Test
  void aDirectionalOpenTelemetryIdReadsTheDatadogTag() {
    span.setTag(Tags.SPAN_KIND, Tags.SPAN_KIND_SERVER);
    span.setTag("http.hostname", "example.com");

    assertEquals("example.com", span.getTag(KnownTags.Inbound.SERVER_ADDRESS));
    assertEquals(span.getTag("server.address"), span.getTag(KnownTags.Inbound.SERVER_ADDRESS));
  }

  private void assertSameByIdAndName(long tagId, String name) {
    assertEquals(span.getTag(name), span.getTag(tagId));
  }
}
