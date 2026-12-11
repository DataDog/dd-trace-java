package datadog.trace.instrumentation.opentracing31;

import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.opentracing.Scope;
import org.junit.jupiter.api.Test;

@WithConfig(key = LEGACY_CONTEXT_MANAGER_ENABLED, value = "false")
class ContextSwapScopeManagerCloseTest extends ScopeManagerCloseTest {
  @Test
  void activeViewLeavesContextIntactAndRetainedScopeRestoresIt() {
    Scope scope = manager.activate(converter.toSpan(child), true);
    try {
      Context.setCaptureEnabled(false);
      manager.active().close();
      manager.active().close();
      assertSame(child, tracer.activeSpan());
      assertFalse(Context.isCaptureEnabled());
      assertFalse(child.isFinished());
    } finally {
      scope.close();
    }
    assertSame(parent, tracer.activeSpan());
    assertFalse(Context.isCaptureEnabled());
    assertTrue(child.isFinished());
  }
}
