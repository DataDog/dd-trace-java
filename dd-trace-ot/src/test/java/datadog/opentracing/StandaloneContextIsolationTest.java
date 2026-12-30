package datadog.opentracing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.context.TraceScope;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDSpan;
import datadog.trace.core.DDSpanContext;
import datadog.trace.test.util.DDJavaSpecification;
import io.opentracing.Scope;
import org.tabletest.junit.TableTest;

class StandaloneContextIsolationTest extends DDJavaSpecification {
  @TableTest({
    "Scenario                    | registerGlobal",
    "without global registration | false         ",
    "with a different global     | true          "
  })
  void tracersKeepTheirOwnContexts(boolean registerGlobal) throws Exception {
    AgentTracer.TracerAPI previous = AgentTracer.get();
    ListWriter firstWriter = new ListWriter();
    ListWriter secondWriter = new ListWriter();
    CoreTracer global = CoreTracer.builder().writer(new ListWriter()).build();
    try (DDTracer first = DDTracer.builder().writer(firstWriter).build();
        DDTracer second = DDTracer.builder().writer(secondWriter).build()) {
      AgentTracer.forceRegister(registerGlobal ? global : AgentTracer.NOOP_TRACER);
      CoreTracer firstCore = (CoreTracer) first.getInternalTracer();
      CoreTracer secondCore = (CoreTracer) second.getInternalTracer();
      ContextKey<String> key = ContextKey.named("standalone-owner");
      OTSpan firstParent = (OTSpan) first.buildSpan("first-parent").start();
      OTSpan secondParent = (OTSpan) second.buildSpan("second-parent").start();
      AgentSpan firstSpan = firstParent.getDelegate();
      AgentSpan secondSpan = secondParent.getDelegate();
      try (ContextScope firstContext = firstCore.attach(firstSpan.with(key, "first"));
          ContextScope secondContext = secondCore.attach(secondSpan.with(key, "second"))) {
        assertSame(firstSpan, ((OTSpan) first.activeSpan()).getDelegate());
        assertSame(secondSpan, ((OTSpan) second.activeSpan()).getDelegate());
        assertEquals("first", firstCore.currentContext().get(key));
        assertEquals("second", secondCore.currentContext().get(key));
        assertSame(Context.root(), global.currentContext());
        assertEquals(firstCore.getTraceId(firstSpan), first.getTraceId());
        assertEquals(secondCore.getTraceId(secondSpan), second.getTraceId());
        assertEquals(Long.toUnsignedString(firstSpan.getSpanId()), first.getSpanId());
        assertEquals(Long.toUnsignedString(secondSpan.getSpanId()), second.getSpanId());
        assertSame(
            ((DDSpanContext) firstSpan.spanContext()).getTraceSegment(), first.getTraceSegment());
        assertSame(
            ((DDSpanContext) secondSpan.spanContext()).getTraceSegment(), second.getTraceSegment());

        firstCore.setCaptureEnabled(false);
        OTSpan child = (OTSpan) first.buildSpan("first-child").start();
        try (Scope ignored = first.activateSpan(child)) {
          assertEquals(firstSpan.getSpanId(), ((DDSpan) child.getDelegate()).getParentId());
          assertSame(child.getDelegate(), AgentSpan.fromContext(firstCore.currentContext()));
          assertEquals("first", firstCore.currentContext().get(key));
          assertFalse(firstCore.isCaptureEnabled());
          assertTrue(secondCore.isCaptureEnabled());
          assertSame(secondSpan, AgentSpan.fromContext(secondCore.currentContext()));
          assertEquals(firstSpan.getTraceId(), firstCore.blackholeSpan().getTraceId());
          try (TraceScope muted = first.muteTracing()) {
            assertEquals(
                firstSpan.getTraceId(),
                AgentSpan.fromContext(firstCore.currentContext()).getTraceId());
            assertSame(secondSpan, AgentSpan.fromContext(secondCore.currentContext()));
            assertEquals("first", firstCore.currentContext().get(key));
          }
          assertSame(child.getDelegate(), AgentSpan.fromContext(firstCore.currentContext()));
          assertFalse(firstCore.isCaptureEnabled());
        } finally {
          child.finish();
        }
        assertSame(firstSpan, AgentSpan.fromContext(firstCore.currentContext()));
        assertSame(secondSpan, AgentSpan.fromContext(secondCore.currentContext()));
        OTSpan secondChild = (OTSpan) second.buildSpan("second-child").start();
        assertEquals(secondSpan.getSpanId(), ((DDSpan) secondChild.getDelegate()).getParentId());
        secondChild.finish();
      } finally {
        firstParent.finish();
        secondParent.finish();
      }
      assertNull(first.activeSpan());
      assertNull(second.activeSpan());
      assertSame(Context.root(), firstCore.currentContext());
      assertSame(Context.root(), secondCore.currentContext());
      firstWriter.waitForTraces(1);
      secondWriter.waitForTraces(1);
      assertEquals(2, firstWriter.firstTrace().size());
      assertEquals(2, secondWriter.firstTrace().size());
      assertTrue(
          firstWriter.firstTrace().stream()
              .allMatch(s -> s.getTraceId().equals(firstSpan.getTraceId())));
      assertTrue(
          secondWriter.firstTrace().stream()
              .allMatch(s -> s.getTraceId().equals(secondSpan.getTraceId())));
    } finally {
      AgentTracer.forceRegister(previous);
      global.close();
    }
  }
}
