package com.datadog.debugger.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.datadog.debugger.sink.ProbeStatusSink;
import datadog.trace.bootstrap.debugger.DebuggerSpan;
import datadog.trace.bootstrap.debugger.ProbeId;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(LegacyContextTestingExtension.class)
class DebuggerTracerTest {

  private static final ProbeId SPAN_ID = new ProbeId("spanProbe-id", 1);

  private CoreTracer tracer;

  @AfterEach
  public void after() {
    if (tracer != null) {
      tracer.close();
    }
    AgentTracer.forceRegister(AgentTracer.NOOP_TRACER);
  }

  @Test
  public void createSpan() {
    tracer = CoreTracer.builder().build();
    AgentTracer.forceRegister(tracer);
    ProbeStatusSink probeStatusSink = mock(ProbeStatusSink.class);
    DebuggerTracer debuggerTracer = new DebuggerTracer(probeStatusSink);
    DebuggerSpan span =
        debuggerTracer.createSpan(SPAN_ID.getEncodedId(), "a-span", new String[] {"foo:bar"});
    AgentSpan underlyingSpan = ((DebuggerTracer.DebuggerSpanImpl) span).underlyingSpan;
    assertEquals("dd.dynamic.span", underlyingSpan.getSpanName());
    assertEquals("a-span", underlyingSpan.getResourceName());
    assertEquals(0, underlyingSpan.getDurationNano());
    assertEquals(
        "dd.dynamic.span",
        AgentSpan.fromScope(((DebuggerTracer.DebuggerSpanImpl) span).currentScope).getSpanName());
    assertEquals(
        "a-span",
        AgentSpan.fromScope(((DebuggerTracer.DebuggerSpanImpl) span).currentScope)
            .getResourceName());
    span.finish();
    assertNotEquals(0, underlyingSpan.getDurationNano());
    verify(probeStatusSink).addEmitting(eq(SPAN_ID.getEncodedId()));
  }

  @Test
  public void setError() {
    tracer = CoreTracer.builder().build();
    AgentTracer.forceRegister(tracer);
    ProbeStatusSink probeStatusSink = mock(ProbeStatusSink.class);
    DebuggerTracer debuggerTracer = new DebuggerTracer(probeStatusSink);
    DebuggerSpan span =
        debuggerTracer.createSpan(SPAN_ID.getEncodedId(), "a-span", new String[] {"foo:bar"});
    span.setError(new IllegalArgumentException("oops"));
    AgentSpan underlyingSpan = ((DebuggerTracer.DebuggerSpanImpl) span).underlyingSpan;
    assertTrue(underlyingSpan.isError());
    span.finish();
    verify(probeStatusSink).addEmitting(eq(SPAN_ID.getEncodedId()));
  }

  @Test
  public void noApi() {
    AgentTracer.forceRegister(AgentTracer.NOOP_TRACER);
    ProbeStatusSink probeStatusSink = mock(ProbeStatusSink.class);
    DebuggerTracer debuggerTracer = new DebuggerTracer(probeStatusSink);
    DebuggerSpan span =
        debuggerTracer.createSpan(SPAN_ID.getEncodedId(), "a-span", new String[] {"foo:bar"});
    assertEquals(DebuggerSpan.NOOP_SPAN, span);
  }
}
