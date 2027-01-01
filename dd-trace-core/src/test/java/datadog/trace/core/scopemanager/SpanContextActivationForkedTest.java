package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.tabletest.junit.TableTest;

@ExtendWith(LegacyContextTestingExtension.class)
@WithConfig(key = LEGACY_CONTEXT_MANAGER_ENABLED, value = "true")
class SpanContextActivationForkedTest extends DDCoreJavaSpecification {
  private static final ContextKey<String> KEY = ContextKey.named("activation-test");

  private CoreTracer tracer;
  private ListWriter writer;

  @BeforeEach
  void setup() {
    writer = new ListWriter();
    tracer = tracerBuilder().writer(writer).build();
    AgentTracer.forceRegister(tracer);
  }

  @AfterEach
  void cleanup() {
    tracer.close();
  }

  @TableTest({
    "Scenario   | standalone",
    "global     | false     ",
    "standalone | true      "
  })
  void activationPreservesLiveContextAndRestoresCapture(boolean standalone) throws Exception {
    Baggage baggage = Baggage.create(singletonMap("customer", "one"));
    AgentSpan parent = tracer.buildSpan("test", "parent").start();
    Context surrounding = parent.with(baggage).with(KEY, "surrounding");
    try (ContextScope ignored = tracer.attach(surrounding)) {
      tracer.setCaptureEnabled(false);
      DDSpan child = (DDSpan) tracer.buildSpan("test", "child").start();
      assertEquals(parent.getSpanId(), child.getParentId());
      try (ContextScope scope = activate(child, standalone)) {
        assertSame(child, AgentSpan.fromScope(scope));
        assertSame(child, AgentSpan.current());
        assertSame(baggage, Baggage.fromContext(tracer.currentContext()));
        assertEquals("surrounding", tracer.currentContext().get(KEY));
        assertTrue(tracer.isCaptureEnabled());
        // Repeated activation preserves the active context and its capture setting.
        tracer.setCaptureEnabled(false);
        try (ContextScope repeated = activate(child, standalone)) {
          assertSame(scope.context(), repeated.context());
          assertSame(scope.context(), tracer.currentContext());
          assertFalse(tracer.isCaptureEnabled());
        }
        assertSame(child, AgentSpan.current());
      } finally {
        child.finish();
      }
      assertSame(surrounding, tracer.currentContext());
      assertFalse(tracer.isCaptureEnabled());
    } finally {
      parent.finish();
    }
    assertSame(Context.root(), tracer.currentContext());
    assertTrue(tracer.isCaptureEnabled());
    writer.waitForTraces(1);
    assertEquals(2, writer.firstTrace().size());
  }

  @TableTest({
    "Scenario   | standalone",
    "global     | false     ",
    "standalone | true      "
  })
  void activationUnwindsExceptionsAndCapturedOwnership(boolean standalone) throws Exception {
    AgentSpan span = tracer.buildSpan("test", "captured").start();
    ContextContinuation continuation;
    try (ContextScope ignored = activate(span, standalone)) {
      continuation = tracer.capture(tracer.currentContext());
      assertThrows(
          IllegalStateException.class,
          () -> {
            try (ContextScope nested = activate(span, standalone)) {
              throw new IllegalStateException("application failure");
            }
          });
      assertSame(span, AgentSpan.current());
    }
    span.finish();
    assertNull(AgentSpan.current());
    assertTrue(writer.isEmpty());
    try (ContextScope resumed = continuation.resume()) {
      assertSame(span, AgentSpan.fromScope(resumed));
      assertSame(span, AgentSpan.current());
    }
    assertSame(Context.root(), tracer.currentContext());
    writer.waitForTraces(1);
    assertEquals(1, writer.firstTrace().size());
  }

  private ContextScope activate(AgentSpan span, boolean standalone) {
    return standalone
        ? tracer.attach(tracer.currentContext().with(span))
        : span.attachWithContext();
  }
}
