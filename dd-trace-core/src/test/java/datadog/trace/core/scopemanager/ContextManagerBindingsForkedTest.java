package datadog.trace.core.scopemanager;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.api.Stateful;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;

@ExtendWith(LegacyContextTestingExtension.class)
class ContextManagerBindingsForkedTest {
  @Test
  void earlyStackUsesLaterBindingsAndOrdinaryConstructionDoesNotReplaceThem() {
    HealthMetrics metrics = mock(HealthMetrics.class);
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    Stateful state = mock(Stateful.class);
    when(profiling.newScopeState(any())).thenReturn(state);
    Context earlyContext = Context.root().with(ContextKey.named("early-context"), "value");
    // Allocate and use the stack before either global binding is available.
    try (ContextScope ignored = earlyContext.attach()) {
      assertSame(earlyContext, Context.current());
    }

    CoreTracer tracer =
        CoreTracer.builder()
            .writer(new ListWriter())
            .healthMetrics(metrics)
            .profilingContextIntegration(profiling)
            .build();
    try {
      AgentSpan span = tracer.startSpan("test", "before-binding");
      try (ContextScope ignored = span.attachWithContext()) {
        assertSame(span, Context.current());
      } finally {
        span.finish();
      }
      verify(metrics, never()).onActivateScope();
      verify(profiling, never()).onAttach();
      verify(profiling, never()).newScopeState(any());

      ContextManagerInstaller.bindHealthMetrics(metrics);
      ContextManagerInstaller.bindProfilingContextIntegration(profiling);
      attachAndClose(tracer);

      ProfilingContextIntegration otherProfiling = mock(ProfilingContextIntegration.class);
      HealthMetrics otherMetrics = mock(HealthMetrics.class);
      CoreTracer other =
          CoreTracer.builder()
              .writer(new ListWriter())
              .healthMetrics(otherMetrics)
              .profilingContextIntegration(otherProfiling)
              .build();
      try {
        assertSame(otherProfiling, other.getProfilingContext());
        new ContinuableScopeManager(1, true);
        ContextManagerInstaller.install();
        attachAndClose(tracer);
      } finally {
        other.close();
      }

      verify(metrics, times(2)).onActivateScope();
      verify(metrics, times(2)).onCloseScope();
      verify(profiling, times(2)).onAttach();
      verify(profiling, times(2)).onDetach();
      verify(profiling, times(2)).newScopeState(any());
      verify(state, times(2)).activate(any());
      verify(state, times(2)).close();
      verify(otherMetrics, never()).onActivateScope();
      verify(otherProfiling, never()).onAttach();
    } finally {
      tracer.close();
    }
  }

  @Test
  void replacingTheTestManagerResetsBothBindings() {
    ContextManagerInstaller.bindHealthMetrics(mock(HealthMetrics.class));
    ContextManagerInstaller.bindProfilingContextIntegration(
        mock(ProfilingContextIntegration.class));

    ContextManagerInstaller.registerForTesting(new ContinuableScopeManager(0, false));

    assertSame(HealthMetrics.NO_OP, ContinuableScopeManager.healthMetrics);
    assertSame(
        ProfilingContextIntegration.NoOp.INSTANCE,
        ContinuableScopeManager.profilingContextIntegration);
  }

  @Test
  void nestedTestingExtensionRestoresThePreviousGlobalBindings()
      throws ReflectiveOperationException {
    HealthMetrics metrics = mock(HealthMetrics.class);
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    ContextManagerInstaller.bindHealthMetrics(metrics);
    ContextManagerInstaller.bindProfilingContextIntegration(profiling);
    ContinuableScopeManager manager = ContextManagerInstaller.legacyScopeManager();
    ExtensionContext nestedContext = mock(ExtensionContext.class);
    ExtensionContext.Store store = mock(ExtensionContext.Store.class);
    Map<Object, Object> values = new HashMap<>();
    when(nestedContext.getStore(any())).thenReturn(store);
    doAnswer(
            invocation -> {
              values.put(invocation.getArgument(0), invocation.getArgument(1));
              return null;
            })
        .when(store)
        .put(any(), any());
    when(store.remove(any())).thenAnswer(invocation -> values.remove(invocation.getArgument(0)));
    LegacyContextTestingExtension nested = new LegacyContextTestingExtension();

    nested.beforeAll(nestedContext);
    assertSame(HealthMetrics.NO_OP, ContinuableScopeManager.healthMetrics);
    assertSame(
        ProfilingContextIntegration.NoOp.INSTANCE,
        ContinuableScopeManager.profilingContextIntegration);
    nested.afterAll(nestedContext);

    assertSame(manager, ContextManagerInstaller.legacyScopeManager());
    assertSame(metrics, ContinuableScopeManager.healthMetrics);
    assertSame(profiling, ContinuableScopeManager.profilingContextIntegration);
  }

  private static void attachAndClose(CoreTracer tracer) {
    AgentSpan span = tracer.startSpan("test", "after-binding");
    try (ContextScope ignored = span.attachWithContext()) {
      assertSame(span, Context.current());
    } finally {
      span.finish();
    }
  }
}
