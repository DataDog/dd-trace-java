package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.TraceInstrumentationConfig.LOGS_INJECTION_ENABLED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.opentracing.DDTracer;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import datadog.trace.test.util.DDJavaSpecification;
import java.lang.reflect.Field;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(LegacyContextTestingExtension.class)
@WithConfig(key = LOGS_INJECTION_ENABLED, value = "true")
class StandaloneCorrelationIdInjectorTest extends DDJavaSpecification {

  @BeforeEach
  void resetInjectorRegistrationForFreshManager() throws ReflectiveOperationException {
    Class<?> injectorType =
        Class.forName("datadog.trace.correlation.CorrelationIdInjectors$InjectorType");
    Field registered = injectorType.getDeclaredField("registered");
    registered.setAccessible(true);
    for (Object type : injectorType.getEnumConstants()) {
      registered.setBoolean(type, false);
    }
  }

  @Test
  void standaloneRegistrationBindsTheTracersOwnScopeMetrics() {
    AgentTracer.TracerAPI previous = AgentTracer.get();
    AgentTracer.forceRegister(AgentTracer.NOOP_TRACER);
    DDTracer tracer = DDTracer.builder().writer(new ListWriter()).build();
    try {
      CoreTracer core = (CoreTracer) AgentTracer.get();
      assertSame(
          core.getHealthMetrics(), ContextManagerInstaller.legacyScopeManager().healthMetrics);
      DDTracer unregistered = DDTracer.builder().writer(new ListWriter()).build();
      try {
        assertSame(
            core.getHealthMetrics(), ContextManagerInstaller.legacyScopeManager().healthMetrics);
      } finally {
        unregistered.close();
      }
    } finally {
      tracer.close();
      AgentTracer.forceRegister(previous);
    }
  }

  @Test
  void recreatingTracersDoesNotDuplicateGlobalCorrelationListeners() {
    ContinuableScopeManager manager = ContextManagerInstaller.legacyScopeManager();
    DDTracer first = DDTracer.builder().build();
    int listeners = manager.scopeListeners.size();
    try {
      assertTrue(listeners > 0, "the available MDC injector should be registered");
      DDTracer second = DDTracer.builder().build();
      try {
        assertEquals(listeners, manager.scopeListeners.size());
      } finally {
        second.close();
      }
    } finally {
      first.close();
    }
    DDTracer replacement = DDTracer.builder().build();
    try {
      assertEquals(listeners, manager.scopeListeners.size());
    } finally {
      replacement.close();
    }
  }
}
