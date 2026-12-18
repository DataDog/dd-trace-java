package datadog.trace.bootstrap.instrumentation.api;

import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import datadog.trace.api.KnownTags;
import org.junit.jupiter.api.Test;

/** {@link AgentSpan}'s id-keyed {@code setMetric} defaults resolve the id and delegate. */
class AgentSpanSetMetricByIdTest {
  private final AgentSpan span = mock(AgentSpan.class, CALLS_REAL_METHODS);

  @Test
  void delegatesEachValueTypeToTheName() {
    span.setMetric(KnownTags.HTTP_RESEND_COUNT, 2);
    span.setMetric(KnownTags.PEER_PORT, 5432L);
    span.setMetric(KnownTags.PARTITION, 1.5F);
    span.setMetric(KnownTags.RECORD_QUEUE_TIME_MS, 2.5D);

    verify(span).setMetric((CharSequence) KnownTags.HTTP_RESEND_COUNT_NAME, 2);
    verify(span).setMetric((CharSequence) KnownTags.PEER_PORT_NAME, 5432L);
    verify(span).setMetric((CharSequence) KnownTags.PARTITION_NAME, 1.5F);
    verify(span).setMetric((CharSequence) KnownTags.RECORD_QUEUE_TIME_MS_NAME, 2.5D);
  }
}
