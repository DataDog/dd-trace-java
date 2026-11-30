package datadog.cws.tls;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.api.DD128bTraceId;
import datadog.trace.test.util.DDJavaSpecification;
import org.junit.jupiter.api.Test;

class TlsTest extends DDJavaSpecification {

  @Test
  void trackSpanScopeListener() {
    DummyTls tls = new DummyTls();
    TlsScopeListener listener = new TlsScopeListener(tls);
    DD128bTraceId parentTraceId = DD128bTraceId.from(10L, 11L);
    long parentSpanId = 12L;
    DD128bTraceId childTraceId = DD128bTraceId.from(20L, 21L);
    long childSpanId = 22L;

    // when
    listener.afterScopeActivated(parentTraceId, parentSpanId);
    listener.afterScopeActivated(childTraceId, childSpanId);
    // then
    assertEquals(childTraceId, tls.getTraceId());
    assertEquals(childSpanId, tls.getSpanId());

    // when
    listener.afterScopeClosed();
    // then
    assertEquals(parentTraceId, tls.getTraceId());
    assertEquals(parentSpanId, tls.getSpanId());
  }
}
