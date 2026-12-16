package datadog.trace.agent.tooling;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.api.GlobalTracer;
import datadog.trace.api.Tracer;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import datadog.trace.test.util.DDJavaSpecification;
import java.lang.reflect.Field;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(LegacyContextTestingExtension.class)
class TracerInstallerHealthMetricsTest extends DDJavaSpecification {
  @Test
  void scopeMetricsUseTheRegisteredTracersSink() throws Exception {
    AgentTracer.TracerAPI previous = AgentTracer.get();
    Tracer previousGlobal = GlobalTracer.get();
    HealthMetrics firstMetrics = mock(HealthMetrics.class);
    HealthMetrics replacementMetrics = mock(HealthMetrics.class);
    CoreTracer first =
        CoreTracer.builder().writer(new ListWriter()).healthMetrics(firstMetrics).build();
    CoreTracer replacement =
        CoreTracer.builder().writer(new ListWriter()).healthMetrics(replacementMetrics).build();
    Context context = Context.root().with(ContextKey.named("scope-health"), "value");
    try {
      TracerInstaller.installGlobalTracer(first);
      try (ContextScope ignored = context.attach()) {
        ContextContinuation continuation = Context.current().capture();
        continuation.release();
      }
      verify(firstMetrics).onActivateScope();
      verify(firstMetrics).onCloseScope();
      verify(firstMetrics).onCaptureContinuation();
      verify(firstMetrics).onFinishContinuation();

      TracerInstaller.forceInstallGlobalTracer(replacement);
      first.close();
      try (ContextScope ignored = context.attach()) {
        // Closing the previous tracer leaves the current tracer's scope metrics intact.
      }
      verify(replacementMetrics).onActivateScope();
      verify(replacementMetrics).onCloseScope();
      verify(firstMetrics, times(1)).onActivateScope();
    } finally {
      first.close();
      replacement.close();
      AgentTracer.forceRegister(previous);
      Field provider = GlobalTracer.class.getDeclaredField("provider");
      provider.setAccessible(true);
      provider.set(null, previousGlobal);
    }
  }
}
