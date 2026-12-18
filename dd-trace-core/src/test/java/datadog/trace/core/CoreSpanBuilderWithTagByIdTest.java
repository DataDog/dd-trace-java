package datadog.trace.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.trace.api.KnownTags;
import datadog.trace.common.writer.ListWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code CoreSpanBuilder.withTag(long, ...)}: a tag set on the builder by id behaves exactly like
 * one set by name, including removal and interception at span start.
 */
class CoreSpanBuilderWithTagByIdTest extends DDCoreJavaSpecification {
  private CoreTracer tracer;
  private DDSpan span;

  @BeforeEach
  void setup() {
    tracer = tracerBuilder().writer(new ListWriter()).build();
  }

  @AfterEach
  void tearDown() {
    if (span != null) {
      span.finish();
    }
    tracer.close();
  }

  private CoreTracer.CoreSpanBuilder builder() {
    return tracer.buildSpan("datadog", "fakeOperation");
  }

  @Test
  void eachValueTypeReadsBackUnderTheName() {
    span =
        (DDSpan)
            builder()
                .withTag(KnownTags.PEER_HOSTNAME, "db.internal")
                .withTag(KnownTags.DB_COMMAND_CANCELLED, true)
                .withTag(KnownTags.HTTP_RESEND_COUNT, 2)
                .withTag(KnownTags.PEER_PORT, 5432L)
                .withTag(KnownTags.RECORD_QUEUE_TIME_MS, 2.5D)
                .withTag(KnownTags.COMPONENT, (Object) "okhttp")
                .start();

    assertEquals("db.internal", span.getTag(KnownTags.PEER_HOSTNAME_NAME));
    assertEquals(true, span.getTag(KnownTags.DB_COMMAND_CANCELLED_NAME));
    assertEquals(2, span.getTag(KnownTags.HTTP_RESEND_COUNT_NAME));
    assertEquals(5432L, span.getTag(KnownTags.PEER_PORT_NAME));
    assertEquals(2.5D, span.getTag(KnownTags.RECORD_QUEUE_TIME_MS_NAME));
    assertEquals("okhttp", span.getTag(KnownTags.COMPONENT_NAME));
  }

  @Test
  void matchesTheSameTagsSetByName() {
    DDSpan byName =
        (DDSpan)
            builder()
                .withTag(KnownTags.PEER_HOSTNAME_NAME, "db.internal")
                .withTag(KnownTags.HTTP_RESEND_COUNT_NAME, 2)
                .withTag(KnownTags.DB_COMMAND_CANCELLED_NAME, true)
                .start();
    span =
        (DDSpan)
            builder()
                .withTag(KnownTags.PEER_HOSTNAME, "db.internal")
                .withTag(KnownTags.HTTP_RESEND_COUNT, 2)
                .withTag(KnownTags.DB_COMMAND_CANCELLED, true)
                .start();
    try {
      for (String name :
          new String[] {
            KnownTags.PEER_HOSTNAME_NAME,
            KnownTags.HTTP_RESEND_COUNT_NAME,
            KnownTags.DB_COMMAND_CANCELLED_NAME
          }) {
        assertEquals(byName.getTag(name), span.getTag(name), name);
      }
    } finally {
      byName.finish();
    }
  }

  @Test
  void aNullOrEmptyValueRemovesAnEarlierTag() {
    span =
        (DDSpan)
            builder()
                .withTag(KnownTags.PEER_HOSTNAME_NAME, "db.internal")
                .withTag(KnownTags.COMPONENT, "okhttp")
                .withTag(KnownTags.PEER_HOSTNAME, (String) null)
                .withTag(KnownTags.COMPONENT, "")
                .start();

    assertNull(span.getTag(KnownTags.PEER_HOSTNAME_NAME));
    assertNull(span.getTag(KnownTags.COMPONENT_NAME));
  }

  @Test
  void aNullObjectRemovesAnEarlierTag() {
    span =
        (DDSpan)
            builder()
                .withTag(KnownTags.PEER_PORT, 5432)
                .withTag(KnownTags.PEER_PORT, (Object) null)
                .start();

    assertNull(span.getTag(KnownTags.PEER_PORT_NAME));
  }

  @Test
  void anUnknownIdIsIgnored() {
    span =
        (DDSpan)
            builder()
                .withTag(0L, "ignored")
                .withTag(0L, 1)
                .withTag(0L, (Object) null)
                .withTag(KnownTags.PEER_HOSTNAME, "db.internal")
                .start();

    assertEquals("db.internal", span.getTag(KnownTags.PEER_HOSTNAME_NAME));
  }

  @Test
  void interceptedTagsAreStillIntercepted() {
    span =
        (DDSpan)
            builder()
                .withTag(KnownTags.SERVICE, "orders-db")
                .withTag(KnownTags.DB_STATEMENT, "select 1")
                .start();

    assertEquals("orders-db", span.getServiceName());
    assertEquals("select 1", span.getResourceName().toString());
    assertNull(span.getTag(KnownTags.DB_STATEMENT_NAME));
  }
}
