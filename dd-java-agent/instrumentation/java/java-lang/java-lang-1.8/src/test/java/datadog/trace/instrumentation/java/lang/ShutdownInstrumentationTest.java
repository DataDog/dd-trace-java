package datadog.trace.instrumentation.java.lang;

import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.CIVISIBILITY;
import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.TRACING;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import datadog.trace.agent.tooling.Instrumenter.MethodTransformer;
import datadog.trace.agent.tooling.InstrumenterModule.TargetSystem;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.instrumentation.shutdown.ShutdownHelper;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.implementation.MethodCall;
import net.bytebuddy.matcher.ElementMatcher;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.tabletest.junit.TableTest;

class ShutdownInstrumentationTest {
  private final ShutdownInstrumentation instrumentation = new ShutdownInstrumentation();

  @Test
  void shutsDownCiVisibilityWithoutApmTracing() {
    assertTrue(instrumentation.isApplicable(EnumSet.of(CIVISIBILITY)));
  }

  @Test
  void preservesTracingShutdown() {
    assertTrue(instrumentation.isApplicable(EnumSet.of(TRACING)));
    assertTrue(instrumentation.isApplicable(EnumSet.of(TRACING, CIVISIBILITY)));
    assertFalse(instrumentation.isApplicable(EnumSet.noneOf(TargetSystem.class)));
  }

  @TableTest({
    "Scenario               | ciVisibilityEnabled | apmTracingEnabled | hookThrows",
    "tracing completion     | false               | true              | false     ",
    "tracing hook failure   | false               | true              | true      ",
    "CI without APM         | true                | false             | false     ",
    "CI without APM failure | true                | false             | true      ",
    "CI with APM            | true                | true              | false     ",
    "CI with APM failure    | true                | true              | true      "
  })
  void drainsTelemetryInTheCorrectShutdownPhase(
      boolean ciVisibilityEnabled, boolean apmTracingEnabled, boolean hookThrows) throws Exception {
    List<String> order = new ArrayList<>();
    InstrumenterConfig config = mock(InstrumenterConfig.class);
    when(config.isCiVisibilityEnabled()).thenReturn(ciVisibilityEnabled);
    when(config.isTraceEnabled()).thenReturn(apmTracingEnabled);
    EnumSet<TargetSystem> enabledSystems = EnumSet.noneOf(TargetSystem.class);
    if (ciVisibilityEnabled) {
      enabledSystems.add(CIVISIBILITY);
    }
    if (apmTracingEnabled) {
      enabledSystems.add(TRACING);
    }
    assertTrue(instrumentation.isApplicable(enabledSystems));

    try (MockedStatic<InstrumenterConfig> configuration = mockStatic(InstrumenterConfig.class);
        MockedStatic<ShutdownHelper> shutdown = mockStatic(ShutdownHelper.class)) {
      configuration.when(InstrumenterConfig::get).thenReturn(config);
      shutdown
          .when(ShutdownHelper::shutdownAgent)
          .thenAnswer(invocation -> {
            order.add("agent-services-stopped");
            order.add("telemetry-drained");
            return null;
          });
      shutdown
          .when(ShutdownHelper::shutdownAgentWithoutTelemetry)
          .thenAnswer(invocation -> {
            order.add("agent-services-stopped");
            return null;
          });
      shutdown
          .when(ShutdownHelper::shutdownTelemetry)
          .thenAnswer(invocation -> {
            order.add("telemetry-drained");
            return null;
          });

      AdviceRegistration registration = new AdviceRegistration();
      instrumentation.methodAdvice(registration);
      Class<?> shutdownHooks =
          new ByteBuddy()
              .subclass(Object.class)
              .defineMethod("runHooks", void.class, Modifier.PUBLIC | Modifier.STATIC)
              .withParameters(Runnable.class)
              .intercept(MethodCall.invoke(Runnable.class.getMethod("run")).onArgument(0))
              .visit(Advice.to(Class.forName(registration.adviceClass)).on(registration.matcher))
              .make()
              .load(getClass().getClassLoader())
              .getLoaded();
      Method runHooks = shutdownHooks.getMethod("runHooks", Runnable.class);
      Runnable hook =
          () -> {
            order.add("session-finished");
            if (hookThrows) {
              throw new IllegalStateException("hook-failed");
            }
          };
      if (hookThrows) {
        InvocationTargetException failure =
            assertThrows(InvocationTargetException.class, () -> runHooks.invoke(null, hook));
        assertEquals("hook-failed", failure.getCause().getMessage());
      } else {
        runHooks.invoke(null, hook);
      }
    }

    assertEquals(
        ciVisibilityEnabled
            ? asList("agent-services-stopped", "session-finished", "telemetry-drained")
            : asList("agent-services-stopped", "telemetry-drained", "session-finished"),
        order);
  }

  private static class AdviceRegistration implements MethodTransformer {
    private ElementMatcher<? super MethodDescription> matcher;
    private String adviceClass;

    @Override
    public void applyAdvices(
        ElementMatcher<? super MethodDescription> matcher,
        String adviceClass,
        String... additionalAdviceClasses) {
      this.matcher = matcher;
      this.adviceClass = adviceClass;
    }
  }
}
