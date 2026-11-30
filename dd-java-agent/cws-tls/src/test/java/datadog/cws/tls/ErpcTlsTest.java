package datadog.cws.tls;

import static com.sun.jna.Native.LONG_SIZE;
import static datadog.cws.tls.ErpcTls.REGISTER_SPAN_TLS_OP;
import static datadog.cws.tls.ErpcTls.TLS_FORMAT;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.jna.Pointer;
import datadog.trace.api.DD128bTraceId;
import datadog.trace.test.util.DDJavaSpecification;
import org.junit.jupiter.api.Test;

class ErpcTlsTest extends DDJavaSpecification {

  @Test
  void registerTraceAndSpanToTls() {
    DummyErpcTls tls = new DummyErpcTls(1000);

    // when
    DD128bTraceId traceId = DD128bTraceId.from(123L, 789L);
    long spanId = 456L;
    tls.registerSpan(123, traceId, spanId);

    // then
    assertEquals(traceId, tls.getTraceId(123));
    assertEquals(spanId, tls.getSpanId(123));
    assertEquals(DD128bTraceId.from(0L, 0L), tls.getTraceId(222));
    assertEquals(0L, tls.getSpanId(111));
  }

  @Test
  void registerTls() {
    // when
    DummyErpcTls tls = new DummyErpcTls(1000);

    // then
    Pointer dataPointer = tls.lastRequest.getDataPointer();
    assertEquals(REGISTER_SPAN_TLS_OP, tls.lastRequest.getOpCode());
    assertEquals(TLS_FORMAT, dataPointer.getLong(0));
    assertEquals(1000L, dataPointer.getLong(LONG_SIZE));
    assertEquals(tls.getTlsPointer(), dataPointer.getPointer(LONG_SIZE * 2));
  }
}
