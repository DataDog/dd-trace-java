package datadog.opentracing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.context.TraceScope;
import datadog.trace.test.util.DDJavaSpecification;
import io.opentracing.Scope;
import io.opentracing.Span;
import org.junit.jupiter.api.Test;

class StandaloneContextForkedTest extends DDJavaSpecification {
  @Test
  void capturedContextKeepsTheStandaloneTraceOpen() throws Exception {
    AgentTracer.TracerAPI previousTracer = AgentTracer.get();
    ListWriter writer = new ListWriter();
    try (DDTracer tracer = DDTracer.builder().writer(writer).build()) {
      Span parent = tracer.buildSpan("parent").start();
      TraceScope.Continuation continuation;
      try (Scope ignored = tracer.activateSpan(parent)) {
        continuation = tracer.captureActiveSpan().hold();
      }
      parent.finish();
      try {
        assertTrue(writer.isEmpty());
        try (TraceScope ignored = continuation.activate()) {
          tracer.buildSpan("child").start().finish();
        }
      } finally {
        continuation.cancel();
      }
      writer.waitForTraces(1);
      assertEquals(1, writer.size());
      assertEquals(2, writer.firstTrace().size());
    } finally {
      AgentTracer.forceRegister(previousTracer);
    }
  }
}
