package datadog.trace.api.propagation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.api.DDTraceId;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

public class W3CTraceParentTest {

  @TableTest({
    "Scenario           | traceIdHex                       | spanIdHex        | sampled | expected                                               ",
    "sampled            | 1                                | 2                | true    | 00-00000000000000000000000000000001-0000000000000002-01",
    "not sampled        | 1                                | 2                | false   | 00-00000000000000000000000000000001-0000000000000002-00",
    "W3C example        | 0af7651916cd43dd8448eb211c80319c | 00f067aa0ba902b7 | true    | 00-0af7651916cd43dd8448eb211c80319c-00f067aa0ba902b7-01",
    "Long.MAX_VALUE ids | 7fffffffffffffff                 | 7fffffffffffffff | true    | 00-00000000000000007fffffffffffffff-7fffffffffffffff-01"
  })
  void buildProducesCorrectFormat(
      String traceIdHex, String spanIdHex, boolean sampled, String expected) {
    DDTraceId traceId = DDTraceId.fromHex(traceIdHex);
    long spanId = Long.parseUnsignedLong(spanIdHex, 16);

    assertEquals(expected, W3CTraceParent.from(traceId, spanId, sampled));
    // the byte builder produces the same value
    assertEquals(expected, W3CTraceParent.build(traceId, spanId, sampled).toString());
  }

  @Test
  void buildMatchesW3CTraceparentFormat() {
    // W3C format: version-traceId(32 hex)-spanId(16 hex)-flags(2 hex)
    String result = W3CTraceParent.from(DDTraceId.from(123456789L), 987654321L, true);
    assertTrue(result.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-(00|01)"));
  }

  @Test
  void buildFromSpanSampled() {
    AgentSpan span = mock(AgentSpan.class);
    AgentSpanContext context = mock(AgentSpanContext.class);
    DDTraceId traceId = DDTraceId.fromHex("0af7651916cd43dd8448eb211c80319c");
    long spanId = 0x00f067aa0ba902b7L;

    when(span.getTraceId()).thenReturn(traceId);
    when(span.getSpanId()).thenReturn(spanId);
    when(span.spanContext()).thenReturn(context);
    when(context.getSamplingPriority()).thenReturn(1);

    assertEquals(
        "00-0af7651916cd43dd8448eb211c80319c-00f067aa0ba902b7-01", W3CTraceParent.from(span));
  }

  @Test
  void buildFromSpanNotSampled() {
    AgentSpan span = mock(AgentSpan.class);
    AgentSpanContext context = mock(AgentSpanContext.class);

    when(span.getTraceId()).thenReturn(DDTraceId.from(1));
    when(span.getSpanId()).thenReturn(2L);
    when(span.spanContext()).thenReturn(context);
    when(context.getSamplingPriority()).thenReturn(0);

    assertEquals(
        "00-00000000000000000000000000000001-0000000000000002-00", W3CTraceParent.from(span));
  }
}
