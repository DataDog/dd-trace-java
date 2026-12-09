package testdog.trace.instrumentation.hk2;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextHandle;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.instrumentation.hk2.Hk2AsyncSuppressionInstrumentation;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import net.bytebuddy.description.method.MethodDescription;
import org.glassfish.hk2.api.ActiveDescriptor;
import org.glassfish.hk2.api.Injectee;
import org.glassfish.hk2.api.ServiceHandle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hk2.internal.ServiceLocatorImpl;

@WithConfig(key = "trace.java_concurrent.enabled", value = "true")
class Hk2AsyncSuppressionForkedTest extends AbstractInstrumentationTest {
  @Test
  void selectsEveryActualLookupOverload() throws Exception {
    Set<Method> expected =
        new HashSet<>(
            Arrays.asList(
                ServiceLocatorImpl.class.getDeclaredMethod("getInjecteeDescriptor", Injectee.class),
                ServiceLocatorImpl.class.getDeclaredMethod(
                    "getService", ActiveDescriptor.class, ServiceHandle.class),
                ServiceLocatorImpl.class.getDeclaredMethod(
                    "getService", ActiveDescriptor.class, ServiceHandle.class, Injectee.class),
                ServiceLocatorImpl.class.getDeclaredMethod(
                    "getService", Class.class, Annotation[].class),
                ServiceLocatorImpl.class.getDeclaredMethod(
                    "getService", Type.class, Annotation[].class),
                ServiceLocatorImpl.class.getDeclaredMethod(
                    "getService", Class.class, String.class, Annotation[].class),
                ServiceLocatorImpl.class.getDeclaredMethod(
                    "getService", Type.class, String.class, Annotation[].class)));
    Set<Method> selected = new HashSet<>();
    AtomicInteger registrations = new AtomicInteger();
    Hk2AsyncSuppressionInstrumentation instrumentation = new Hk2AsyncSuppressionInstrumentation();
    assertEquals(ServiceLocatorImpl.class.getName(), instrumentation.instrumentedType());
    instrumentation.methodAdvice((matcher, advice, additional) -> {
      registrations.incrementAndGet();
      assertFalse(advice.isEmpty());
      assertDoesNotThrow(() -> Class.forName(advice));
      for (Method method : ServiceLocatorImpl.class.getDeclaredMethods()) {
        if (matcher.matches(new MethodDescription.ForLoadedMethod(method))) {
          selected.add(method);
        }
      }
    });
    assertEquals(1, registrations.get());
    assertEquals(expected, selected);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void suppressesCaptureInInjecteeLookup(boolean captureEnabled) {
    verifyLookup(true, captureEnabled);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void suppressesCaptureInServiceLookup(boolean captureEnabled) {
    verifyLookup(false, captureEnabled);
  }

  private static void verifyLookup(boolean injecteeLookup, boolean captureEnabled) {
    ContextHandle original = Context.current().checkpoint();
    boolean originalCaptureEnabled = Context.isCaptureEnabled();
    try {
      ServiceLocatorImpl locator = new ServiceLocatorImpl("async-suppression", null);
      try {
        Observation observation = new Observation();
        Supplier<Object> lookup;
        if (injecteeLookup) {
          Injectee injectee = mock(Injectee.class);
          when(injectee.getRequiredType()).thenAnswer(ignored -> observation.requiredType());
          when(injectee.getRequiredQualifiers()).thenReturn(Collections.emptySet());
          lookup = () -> locator.getInjecteeDescriptor(injectee);
        } else {
          ParameterizedType contract =
              new ParameterizedType() {
                @Override
                public Type getRawType() {
                  return observation.requiredType();
                }

                @Override
                public Type[] getActualTypeArguments() {
                  return new Type[] {String.class};
                }

                @Override
                public Type getOwnerType() {
                  return null;
                }
              };
          lookup = () -> locator.getService(contract);
        }
        try (ContextScope ignored = observation.caller.attach()) {
          Context.setCaptureEnabled(captureEnabled);
          observation.assertRestored(captureEnabled);
          assertNull(lookup.get());
          assertTrue(observation.calls > 0, "lookup must reach its synchronous collaborator");
          observation.assertRestored(captureEnabled);

          int previousCalls = observation.calls;
          RuntimeException failure = new IllegalStateException("lookup failure");
          observation.failure = failure;
          assertSame(failure, assertThrows(RuntimeException.class, lookup::get));
          assertTrue(observation.calls > previousCalls, "failure must follow an observation");
          observation.assertRestored(captureEnabled);
        }
      } finally {
        locator.shutdown();
      }
    } finally {
      original.swap();
      Context.setCaptureEnabled(originalCaptureEnabled);
    }
  }

  private static final class Observation {
    private final Context caller = Context.root().with(ContextKey.named("hk2-caller"), "caller");
    private int calls;
    private RuntimeException failure;

    private Type requiredType() {
      calls++;
      assertSame(caller, Context.current());
      assertFalse(Context.isCaptureEnabled());
      assertCaptured(Context.root());
      if (failure != null) {
        throw failure;
      }
      return List.class;
    }

    private void assertRestored(boolean captureEnabled) {
      assertSame(caller, Context.current());
      assertEquals(captureEnabled, Context.isCaptureEnabled());
      assertCaptured(captureEnabled ? caller : Context.root());
    }

    private void assertCaptured(Context expected) {
      ContextContinuation continuation = Context.current().capture();
      try {
        assertSame(expected, continuation.context());
      } finally {
        continuation.release();
      }
    }
  }
}
