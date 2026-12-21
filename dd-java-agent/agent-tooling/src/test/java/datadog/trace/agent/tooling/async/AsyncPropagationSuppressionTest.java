package datadog.trace.agent.tooling.async;

import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.TRACING;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_ENABLED;
import static net.bytebuddy.matcher.ElementMatchers.isTypeInitializer;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.AgentInstaller;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule.TargetSystem;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.lang.reflect.InvocationTargetException;
import java.util.Set;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.matcher.ElementMatcher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(WithConfigExtension.class)
class AsyncPropagationSuppressionTest {
  private static final Context CALLER = Context.root().with(ContextKey.named("caller"), "test");

  @Test
  void restoresCaptureAfterNestedCalls() throws Exception {
    Class<?> fixture = instrument();
    try (ContextScope scope = CALLER.attach()) {
      assertSame(
          Context.root(),
          fixture.getMethod("assertNestedCaptureSuppressed", Context.class).invoke(null, CALLER));
      assertSame(CALLER, Context.current());
      assertSame(CALLER, fixture.getMethod("capture").invoke(null));
    }
  }

  @Test
  void restoresCaptureAndPreservesTheOriginalException() throws Exception {
    Class<?> fixture = instrument();
    try (ContextScope scope = CALLER.attach()) {
      RuntimeException failure = new RuntimeException("application failure");
      InvocationTargetException thrown =
          assertThrows(
              InvocationTargetException.class,
              () ->
                  fixture
                      .getMethod("assertCaptureSuppressedAndThrow", RuntimeException.class)
                      .invoke(null, failure));
      assertSame(failure, thrown.getCause());
      assertSame(CALLER, Context.current());
      assertSame(CALLER, fixture.getMethod("capture").invoke(null));
    }
  }

  @Test
  void preservesDisabledCapture() throws Exception {
    Class<?> fixture = instrument();
    try (ContextScope scope = CALLER.attach()) {
      Context.setCaptureEnabled(false);
      assertSame(
          Context.root(),
          fixture.getMethod("assertNestedCaptureSuppressed", Context.class).invoke(null, CALLER));
      assertFalse(Context.isCaptureEnabled());
      assertSame(CALLER, Context.current());
    }
  }

  @Test
  void restoresDefaultCaptureWithoutAnActiveContext() throws Exception {
    Class<?> fixture = instrument();
    assertSame(Context.root(), Context.current());
    assertTrue(Context.isCaptureEnabled());
    try {
      assertSame(
          Context.root(),
          fixture
              .getMethod("assertNestedCaptureSuppressed", Context.class)
              .invoke(null, Context.root()));
      assertTrue(Context.isCaptureEnabled());
    } finally {
      Context.setCaptureEnabled(true);
    }
  }

  @Test
  void suppressesCaptureDuringClassInitialization() throws Exception {
    Class<?> fixture = instrument();
    try (ContextScope scope = CALLER.attach()) {
      assertSame(Context.root(), fixture.getField("INITIALIZER_CAPTURE").get(null));
      assertSame(CALLER, Context.current());
      assertSame(CALLER, fixture.getMethod("capture").invoke(null));
    }
  }

  @Test
  @WithConfig(key = TRACE_ENABLED, value = "false")
  @WithConfig(key = "trace.java_concurrent.enabled", value = "true")
  void staysApplicableWhenTracingIsDisabled() {
    TestSuppression suppression = new TestSuppression();
    Set<TargetSystem> enabledSystems = AgentInstaller.getEnabledSystems();
    assertFalse(enabledSystems.contains(TRACING));
    assertTrue(suppression.isApplicable(enabledSystems));
    assertTrue(suppression.isEnabled());
  }

  @Test
  @WithConfig(key = "trace.java_concurrent.enabled", value = "false")
  void honorsJavaConcurrentDisablement() {
    assertFalse(new TestSuppression().isEnabled());
  }

  private static Class<?> instrument() throws ClassNotFoundException {
    TestSuppression suppression = new TestSuppression();
    ClassLoader classLoader = Fixture.class.getClassLoader();
    Class<?> target = classLoader.loadClass(suppression.instrumentedType());
    class AdviceHolder {
      AsmVisitorWrapper visitor;
    }
    AdviceHolder adviceHolder = new AdviceHolder();
    suppression.methodAdvice((matcher, advice, additional) -> {
      try {
        adviceHolder.visitor = Advice.to(classLoader.loadClass(advice)).on(matcher);
      } catch (ClassNotFoundException e) {
        throw new AssertionError(e);
      }
    });
    return new ByteBuddy()
        .redefine(target)
        .visit(adviceHolder.visitor)
        .make()
        .load(classLoader, ClassLoadingStrategy.Default.CHILD_FIRST)
        .getLoaded();
  }

  private static final class TestSuppression extends AsyncPropagationSuppressingInstrumentation
      implements Instrumenter.ForSingleType {

    @Override
    public String instrumentedType() {
      return Fixture.class.getName();
    }

    @Override
    protected ElementMatcher<? super MethodDescription> suppressedMethods() {
      return isTypeInitializer()
          .or(
              namedOneOf(
                  "assertNestedCaptureSuppressed", "inner", "assertCaptureSuppressedAndThrow"));
    }
  }

  public static class Fixture {
    public static final Context INITIALIZER_CAPTURE = capture();

    public static Context assertNestedCaptureSuppressed(Context expected) {
      assertSame(expected, Context.current());
      assertFalse(Context.isCaptureEnabled());
      assertSame(Context.root(), inner());
      assertFalse(Context.isCaptureEnabled());
      return capture();
    }

    public static Context inner() {
      return capture();
    }

    public static void assertCaptureSuppressedAndThrow(RuntimeException failure) {
      assertSame(Context.root(), capture());
      throw failure;
    }

    public static Context capture() {
      ContextContinuation continuation = Context.current().capture();
      try {
        return continuation.context();
      } finally {
        continuation.release();
      }
    }
  }
}
