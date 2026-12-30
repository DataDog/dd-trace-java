package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import datadog.context.ContextScope;
import datadog.metrics.api.statsd.StatsDClient;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(LegacyContextTestingExtension.class)
@WithConfig(key = LEGACY_CONTEXT_MANAGER_ENABLED, value = "true")
@WithConfig(key = "trace.scope.iteration.keep.alive", value = "1")
class IterationSpansForkedTest extends DDCoreJavaSpecification {

  ListWriter writer;
  CoreTracer tracer;
  StatsDClient statsDClient;

  @BeforeEach
  void setup() {
    writer = new ListWriter();
    statsDClient = mock(StatsDClient.class);
    tracer = tracerBuilder().writer(writer).statsDClient(statsDClient).build();
    AgentTracer.forceRegister(tracer);
  }

  @AfterEach
  void cleanup() throws Exception {
    tracer.close();
  }

  @Test
  void iterationContextPreservesBaggageAndRestoresSurroundingContext() {
    AgentSpan parent = tracer.buildSpan("test", "parent").start();
    Baggage outer = Baggage.create(singletonMap("user.id", "outer"));
    Baggage message = Baggage.create(singletonMap("user.id", "message"));
    try (ContextScope ignored = tracer.attach(parent.with(outer))) {
      AgentSpan span = tracer.buildSpan("test", "message").start();
      AgentTracer.TracerAPI tracerApi = tracer;
      tracerApi.activateNext(span.with(message));
      assertSame(span, AgentSpan.current());
      assertSame(message, Baggage.current());
      tracer.closePrevious(true);
      assertTrue(spanFinished(span));
      assertSame(parent, AgentSpan.current());
      assertSame(outer, Baggage.current());
    } finally {
      parent.finish();
    }
    assertNull(Baggage.current());
  }

  @Test
  void rootIterationScopeLifecycle() throws Exception {
    tracer.closePrevious(true);
    AgentSpan span1 = tracer.buildSpan("datadog", "next1").start();
    ContextScope scope1 = tracer.activateNext(span1);

    assertTrue(writer.isEmpty());
    assertSame(span1, AgentSpan.fromScope(scope1));
    assertSame(span1, AgentSpan.current());
    assertFalse(spanFinished(span1));

    tracer.closePrevious(true);
    AgentSpan span2 = tracer.buildSpan("datadog", "next2").start();
    ContextScope scope2 = tracer.activateNext(span2);

    assertTrue(spanFinished(span1));
    assertEquals(1, writer.size());
    assertSame(span1, writer.get(0).get(0));
    assertSame(span2, AgentSpan.fromScope(scope2));
    assertSame(span2, AgentSpan.current());
    assertFalse(spanFinished(span2));

    tracer.closePrevious(true);
    AgentSpan span3 = tracer.buildSpan("datadog", "next3").start();
    Baggage baggage = Baggage.create(singletonMap("user.id", "message"));
    ContextScope scope3 = tracer.activateNext(span3.with(baggage));
    assertSame(baggage, Baggage.current());
    writer.waitForTraces(2);

    assertTrue(spanFinished(span2));
    assertEquals(2, writer.size());
    assertSame(span3, AgentSpan.fromScope(scope3));
    assertSame(span3, AgentSpan.current());
    assertFalse(spanFinished(span3));

    // 'next3' should time out & finish after 1s
    writer.waitForTraces(3);

    assertTrue(spanFinished(span3));
    assertEquals(3, writer.size());
    assertNull(AgentSpan.current());
    assertNull(Baggage.current());
  }

  @Test
  void nonRootIterationScopeLifecycle() throws Exception {
    AgentSpan span0 = tracer.buildSpan("datadog", "parent").start();
    ContextScope scope0 = tracer.attach(tracer.currentContext().with(span0));

    tracer.closePrevious(true);
    AgentSpan span1 = tracer.buildSpan("datadog", "next1").start();
    ContextScope scope1 = tracer.activateNext(span1);

    assertTrue(writer.isEmpty());
    assertSame(span1, AgentSpan.fromScope(scope1));
    assertSame(span1, AgentSpan.current());
    assertFalse(spanFinished(span1));

    tracer.closePrevious(true);
    AgentSpan span2 = tracer.buildSpan("datadog", "next2").start();
    ContextScope scope2 = tracer.activateNext(span2);

    assertTrue(spanFinished(span1));
    assertTrue(writer.isEmpty());
    assertSame(span2, AgentSpan.fromScope(scope2));
    assertSame(span2, AgentSpan.current());
    assertFalse(spanFinished(span2));

    tracer.closePrevious(true);
    AgentSpan span3 = tracer.buildSpan("datadog", "next3").start();
    ContextScope scope3 = tracer.activateNext(span3);

    assertTrue(spanFinished(span2));
    assertTrue(writer.isEmpty());
    assertSame(span3, AgentSpan.fromScope(scope3));
    assertSame(span3, AgentSpan.current());
    assertFalse(spanFinished(span3));

    scope0.close();
    span0.finish();
    // closing the parent scope will close & finish 'next3'
    writer.waitForTraces(1);

    assertTrue(spanFinished(span3));
    assertTrue(spanFinished(span0));
    sortSpansByStart();
    List<DDSpan> trace = writer.get(0);
    assertEquals(4, trace.size());
    assertSame(span0, trace.get(0));
    assertSame(span1, trace.get(1));
    assertSame(span2, trace.get(2));
    assertSame(span3, trace.get(3));
    assertNull(AgentSpan.current());
  }

  @Test
  void nestedIterationScopeLifecycle() throws Exception {
    tracer.closePrevious(true);
    AgentSpan span1 = tracer.buildSpan("datadog", "next").start();
    ContextScope scope1 = tracer.activateNext(span1);

    assertTrue(writer.isEmpty());
    assertSame(span1, AgentSpan.fromScope(scope1));
    assertSame(span1, AgentSpan.current());
    assertFalse(spanFinished(span1));

    AgentSpan span1A = tracer.buildSpan("datadog", "method").start();
    ContextScope scope1A = tracer.attach(tracer.currentContext().with(span1A));

    tracer.closePrevious(true);
    AgentSpan span1A1 = tracer.buildSpan("datadog", "next").start();
    ContextScope scope1A1 = tracer.activateNext(span1A1);

    assertFalse(spanFinished(span1));
    assertTrue(writer.isEmpty());
    assertSame(span1A1, AgentSpan.fromScope(scope1A1));
    assertSame(span1A1, AgentSpan.current());
    assertFalse(spanFinished(span1A1));

    tracer.closePrevious(true);
    AgentSpan span1A2 = tracer.buildSpan("datadog", "next").start();
    ContextScope scope1A2 = tracer.activateNext(span1A2);

    assertTrue(spanFinished(span1A1));
    assertTrue(writer.isEmpty());
    assertSame(span1A2, AgentSpan.fromScope(scope1A2));
    assertSame(span1A2, AgentSpan.current());
    assertFalse(spanFinished(span1A2));

    // closing the intervening scope will close & finish 'next1A2'
    scope1A.close();
    span1A.finish();

    assertTrue(spanFinished(span1A2));
    assertTrue(spanFinished(span1A));
    assertFalse(spanFinished(span1));
    assertTrue(writer.isEmpty());

    // 'next1' should time out & finish after 1s to complete the trace
    writer.waitForTraces(1);

    assertTrue(spanFinished(span1));
    sortSpansByStart();
    List<DDSpan> trace = writer.get(0);
    assertEquals(4, trace.size());
    assertSame(span1, trace.get(0));
    assertSame(span1A, trace.get(1));
    assertSame(span1A1, trace.get(2));
    assertSame(span1A2, trace.get(3));
    assertNull(AgentSpan.current());
  }

  private boolean spanFinished(AgentSpan span) {
    return span instanceof DDSpan && ((DDSpan) span).isFinished();
  }

  private void sortSpansByStart() {
    writer.firstTrace().sort(Comparator.comparingLong(DDSpan::getStartTimeNano));
  }
}
