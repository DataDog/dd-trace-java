package datadog.trace.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import datadog.trace.api.KnownTags;
import datadog.trace.common.writer.ListWriter;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code DDSpan.setMetric(long, ...)}: setting a known metric by id behaves exactly like setting it
 * by name.
 */
class DDSpanSetMetricByIdTest extends DDCoreJavaSpecification {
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
  void eachValueTypeReadsBackUnderTheName() {
    span.setMetric(KnownTags.HTTP_RESEND_COUNT, 2);
    span.setMetric(KnownTags.PEER_PORT, 5432L);
    span.setMetric(KnownTags.PARTITION, 1.5F);
    span.setMetric(KnownTags.RECORD_QUEUE_TIME_MS, 2.5D);

    assertEquals(2, span.getTag(KnownTags.HTTP_RESEND_COUNT_NAME));
    assertEquals(5432L, span.getTag(KnownTags.PEER_PORT_NAME));
    assertEquals(1.5F, span.getTag(KnownTags.PARTITION_NAME));
    assertEquals(2.5D, span.getTag(KnownTags.RECORD_QUEUE_TIME_MS_NAME));
  }

  @Test
  void matchesTheSameMetricsSetByName() {
    DDSpan byName = (DDSpan) tracer.buildSpan("datadog", "fakeOperation").start();
    try {
      byName.setMetric(KnownTags.HTTP_RESEND_COUNT_NAME, 2);
      byName.setMetric(KnownTags.RECORD_QUEUE_TIME_MS_NAME, 2.5D);
      span.setMetric(KnownTags.HTTP_RESEND_COUNT, 2);
      span.setMetric(KnownTags.RECORD_QUEUE_TIME_MS, 2.5D);

      assertEquals(
          byName.getTag(KnownTags.HTTP_RESEND_COUNT_NAME),
          span.getTag(KnownTags.HTTP_RESEND_COUNT_NAME)
      );
      assertEquals(
          byName.getTag(KnownTags.RECORD_QUEUE_TIME_MS_NAME),
          span.getTag(KnownTags.RECORD_QUEUE_TIME_MS_NAME)
      );
    } finally {
      byName.finish();
    }
  }

  @Test
  void anIdReplacesAValueSetUnderTheName() {
    span.setMetric(KnownTags.PEER_PORT_NAME, 8080);

    span.setMetric(KnownTags.PEER_PORT, 443);

    assertEquals(443, span.getTag(KnownTags.PEER_PORT_NAME));
  }

  @Test
  void anUnknownIdIsIgnored() {
    Map<String, Object> before = new HashMap<>(span.getTags());

    span.setMetric(0L, 1);
    span.setMetric(0L, 1L);
    span.setMetric(0L, 1F);
    span.setMetric(0L, 1D);

    assertEquals(before, new HashMap<>(span.getTags()));
  }
}
