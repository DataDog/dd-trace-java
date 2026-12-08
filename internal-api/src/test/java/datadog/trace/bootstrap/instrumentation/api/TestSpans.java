package datadog.trace.bootstrap.instrumentation.api;

import static datadog.trace.bootstrap.instrumentation.api.InternalContextKeys.SPAN_KEY;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.context.Context;

/** Spans that name the logical trace they belong to, for tests of the CPA hooks. */
final class TestSpans {
  private TestSpans() {}

  /**
   * A span {@code spanId} of {@code state}'s trace ({@code null}: a trace that is not sampled),
   * which is also the active span of any context it is stored into.
   */
  static AgentSpan span(long spanId, LogicalTraceState state) {
    AgentTraceCollector collector = mock(AgentTraceCollector.class);
    when(collector.getLogicalTraceState()).thenReturn(state);
    AgentSpanContext spanContext = mock(AgentSpanContext.class);
    when(spanContext.getTraceCollector()).thenReturn(collector);
    AgentSpan span = mock(AgentSpan.class);
    when(span.spanContext()).thenReturn(spanContext);
    when(span.getSpanId()).thenReturn(spanId);
    when(span.get(SPAN_KEY)).thenReturn(span);
    when(span.storeInto(any(Context.class)))
        .thenAnswer(invocation -> ((Context) invocation.getArgument(0)).with(SPAN_KEY, span));
    return span;
  }
}
