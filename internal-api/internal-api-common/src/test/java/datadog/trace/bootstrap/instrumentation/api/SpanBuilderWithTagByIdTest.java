package datadog.trace.bootstrap.instrumentation.api;

import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import datadog.trace.api.KnownTags;
import org.junit.jupiter.api.Test;

/**
 * {@link AgentTracer.SpanBuilder}'s id-keyed {@code withTag} defaults resolve the id to its name
 * and delegate to the name-keyed overload.
 */
class SpanBuilderWithTagByIdTest {
  private final AgentTracer.SpanBuilder builder =
      mock(AgentTracer.SpanBuilder.class, CALLS_REAL_METHODS);

  @Test
  void delegatesEachValueTypeToTheName() {
    builder.withTag(KnownTags.PEER_HOSTNAME, "db.internal");
    builder.withTag(KnownTags.DD_PROFILING_ENABLED, true);
    builder.withTag(KnownTags.HTTP_RESEND_COUNT, 2);
    builder.withTag(KnownTags.PEER_PORT, 5432L);
    builder.withTag(KnownTags.PARTITION, 1.5F);
    builder.withTag(KnownTags.RECORD_QUEUE_TIME_MS, 2.5D);
    builder.withTag(KnownTags.COMPONENT, (Object) "okhttp");

    verify(builder).withTag(KnownTags.PEER_HOSTNAME_NAME, "db.internal");
    verify(builder).withTag(KnownTags.DD_PROFILING_ENABLED_NAME, true);
    verify(builder).withTag(KnownTags.HTTP_RESEND_COUNT_NAME, (Number) 2);
    verify(builder).withTag(KnownTags.PEER_PORT_NAME, (Number) 5432L);
    verify(builder).withTag(KnownTags.PARTITION_NAME, (Number) 1.5F);
    verify(builder).withTag(KnownTags.RECORD_QUEUE_TIME_MS_NAME, (Number) 2.5D);
    verify(builder).withTag(KnownTags.COMPONENT_NAME, (Object) "okhttp");
  }
}
