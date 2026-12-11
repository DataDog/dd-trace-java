package testdog.trace.instrumentation.ehcache;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextHandle;
import datadog.context.ContextKey;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.instrumentation.ehcache.EhcacheAsyncSuppressionInstrumentation;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import net.bytebuddy.description.method.MethodDescription;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objenesis.ObjenesisStd;

@WithConfig(key = "trace.java_concurrent.enabled", value = "true")
class EhcacheAsyncSuppressionForkedTest extends AbstractInstrumentationTest {

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void suppressesCaptureInActualScheduleAndRestoresItOnBothExits(boolean captureEnabled)
      throws Exception {
    EhcacheAsyncSuppressionInstrumentation instrumentation =
        new EhcacheAsyncSuppressionInstrumentation();
    Class<?> factoryType = Class.forName(instrumentation.instrumentedType());
    Method schedule = factoryType.getDeclaredMethod("schedule", Callable.class);
    assertTrue(Modifier.isProtected(schedule.getModifiers()));
    assertSame(Future.class, schedule.getReturnType());
    assertEquals(1, schedule.getTypeParameters().length);
    int[] registrations = {0};
    instrumentation.methodAdvice((matcher, advice, additional) -> {
      assertTrue(matcher.matches(new MethodDescription.ForLoadedMethod(schedule)));
      assertFalse(advice.isEmpty());
      assertDoesNotThrow(() -> Class.forName(advice));
      registrations[0]++;
    });
    assertEquals(1, registrations[0]);
    schedule.setAccessible(true);

    // Avoid opening Ehcache's disk files and starting its expiry/writer tasks.
    Object factory = new ObjenesisStd().newInstance(factoryType);
    Context caller = Context.root().with(ContextKey.named("ehcache-caller"), "test");
    ObservingExecutor executor = new ObservingExecutor(caller);
    ContextHandle original = Context.current().checkpoint();
    try {
      Field diskWriter = factoryType.getDeclaredField("diskWriter");
      diskWriter.setAccessible(true);
      diskWriter.set(factory, executor);
      caller.swap();
      Context.setCaptureEnabled(captureEnabled);
      executor.assertCallerState(captureEnabled);
      Callable<Object> task = () -> null;

      assertSame(executor.result, schedule.invoke(factory, task));
      assertEquals(1, executor.observations);
      executor.assertCallerState(captureEnabled);

      RejectedExecutionException failure = new RejectedExecutionException("disk writer rejected");
      executor.failure = failure;
      InvocationTargetException thrown =
          assertThrows(InvocationTargetException.class, () -> schedule.invoke(factory, task));
      assertSame(failure, thrown.getCause());
      assertEquals(2, executor.observations);
      executor.assertCallerState(captureEnabled);
    } finally {
      try {
        executor.shutdownNow();
      } finally {
        original.swap();
      }
    }
  }

  private static final class ObservingExecutor extends ScheduledThreadPoolExecutor {
    private final Context caller;
    private final FutureTask<Object> result = new FutureTask<>(() -> null);
    private RejectedExecutionException failure;
    private int observations;

    private ObservingExecutor(Context caller) {
      super(1);
      this.caller = caller;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> Future<T> submit(Callable<T> task) {
      observations++;
      assertCallerState(false);
      if (failure != null) {
        throw failure;
      }
      return (Future<T>) result;
    }

    private void assertCallerState(boolean captureEnabled) {
      assertSame(caller, Context.current());
      assertEquals(captureEnabled, Context.isCaptureEnabled());
      ContextContinuation continuation = Context.current().capture();
      try {
        assertSame(captureEnabled ? caller : Context.root(), continuation.context());
      } finally {
        continuation.release();
      }
    }
  }
}
