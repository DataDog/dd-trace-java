package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.context.propagation.Propagators;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.DDSpan;
import datadog.trace.core.ScopeManagerTestBridge;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.tabletest.junit.TableTest;

@ExtendWith(LegacyContextTestingExtension.class)
@WithConfig(key = LEGACY_CONTEXT_MANAGER_ENABLED, value = "true")
@WithConfig(key = TRACE_PROPAGATION_STYLE, value = "datadog,tracecontext,baggage")
class OverdueIterationContextForkedTest extends DDCoreJavaSpecification {
  private static final ContextKey<String> KEY = ContextKey.named("overdue-iteration-test");

  private CoreTracer tracer;

  @BeforeEach
  void setup() {
    tracer = tracerBuilder().writer(new ListWriter()).build();
    AgentTracer.forceRegister(tracer);
  }

  @AfterEach
  void cleanup() {
    tracer.close();
  }

  @TableTest({
    "Scenario                    | standalone | manual | reuseSpan",
    "global automatic            | false      | false  | false    ",
    "global automatic same span  | false      | false  | true     ",
    "global manual               | false      | true   | false    ",
    "global manual same span     | false      | true   | true     ",
    "standalone automatic        | true       | false  | false    ",
    "standalone automatic same   | true       | false  | true     ",
    "standalone manual           | true       | true   | false    ",
    "standalone manual same span | true       | true   | true     "
  })
  void overdueIterationIsExcludedFromCurrentContext(
      boolean standalone, boolean manual, boolean reuseSpan) {
    ContinuableScopeManager manager = ScopeManagerTestBridge.getScopeManager(tracer);
    AgentSpan expired = tracer.startSpan("test", "iteration");
    Baggage baggage = Baggage.create(singletonMap("customer", "expired"));
    Context context = expired.with(baggage).with(KEY, "expired");
    ContextScope iteration = tracer.activateNext(context);
    Map<String, String> headers = new HashMap<>();
    Propagators.defaultPropagator().inject(tracer.currentContext(), headers, Map::put);
    assertEquals("customer=expired", headers.get("baggage"));
    ContextContinuation independent = tracer.capture(tracer.currentContext());
    tracer.setCaptureEnabled(false);
    // The cleaner only publishes the overdue marker. Stack mutation stays on this thread.
    manager.scopeStack().overdueRootScope = (ContinuableScope) iteration;
    expired.finishWithEndToEnd();
    try {
      assertSame(Context.root(), tracer.currentContext());
      assertNull(AgentSpan.current());
      assertTrue(tracer.isCaptureEnabled());
      headers.clear();
      Propagators.defaultPropagator().inject(tracer.currentContext(), headers, Map::put);
      assertTrue(headers.isEmpty());
      ContextContinuation afterExpiry = tracer.capture(tracer.currentContext());
      try (ContextScope ignored = afterExpiry.resume()) {
        assertSame(Context.root(), tracer.currentContext());
      }
      AgentSpan next = reuseSpan ? expired : tracer.startSpan("test", "next");
      if (!reuseSpan) {
        assertEquals(0, ((DDSpan) next).getParentId());
      }
      Context current = standalone ? tracer.currentContext() : Context.current();
      try (ContextScope scope =
          manual
              ? (standalone
                  ? tracer.manualAttach(current.with(next))
                  : current.with(next).manualAttach())
              : (standalone ? tracer.attach(current.with(next)) : next.attachWithContext())) {
        assertNotSame(iteration, scope);
        assertSame(next, AgentSpan.current());
        assertNull(tracer.currentContext().get(KEY));
        assertNull(Baggage.fromContext(tracer.currentContext()));
        if (!manual) {
          assertTrue(tracer.isCaptureEnabled());
        }
        headers.clear();
        Propagators.defaultPropagator().inject(tracer.currentContext(), headers, Map::put);
        assertNull(headers.get("baggage"));
        assertEquals(next.getTraceId().toString(), headers.get("x-datadog-trace-id"));
      } finally {
        if (!reuseSpan) {
          next.finish();
        }
      }
      assertSame(Context.root(), tracer.currentContext());
      assertTrue(tracer.isCaptureEnabled());
      // A separately captured continuation retains its context and lifetime after expiry.
      try (ContextScope ignored = independent.resume()) {
        assertSame(expired, AgentSpan.current());
        assertSame(baggage, Baggage.fromContext(tracer.currentContext()));
        assertEquals("expired", tracer.currentContext().get(KEY));
      }
      assertSame(Context.root(), tracer.currentContext());
    } finally {
      independent.release();
      iteration.close();
    }
  }
}
