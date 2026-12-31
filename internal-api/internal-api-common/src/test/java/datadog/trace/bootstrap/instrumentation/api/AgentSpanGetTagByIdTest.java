package datadog.trace.bootstrap.instrumentation.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import datadog.trace.api.KnownTags;
import org.junit.jupiter.api.Test;

/**
 * {@link AgentSpan#getTag(long)}: the default resolves the id to its name and delegates.
 */
class AgentSpanGetTagByIdTest {
  private final AgentSpan span = mock(AgentSpan.class, CALLS_REAL_METHODS);

  @Test
  void delegatesToTheNameKeyedGetter() {
    doReturn("db.internal").when(span).getTag(KnownTags.PEER_HOSTNAME_NAME);

    assertEquals("db.internal", span.getTag(KnownTags.PEER_HOSTNAME));
    verify(span).getTag(KnownTags.PEER_HOSTNAME_NAME);
  }

  /**
   * An unregistered tag's id (0) has no name: no tag, and no name-keyed call with a null name.
   */
  @Test
  void anIdWithNoNameHasNoTag() {
    assertNull(span.getTag(0L));
    verify(span, never()).getTag(nullable(String.class));
  }
}
