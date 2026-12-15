package datadog.trace.instrumentation.junit5.execution;

import datadog.trace.api.telemetry.LogCollector;
import datadog.trace.util.MethodHandles;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.UnaryOperator;
import javax.annotation.Nullable;
import org.junit.platform.commons.util.ClassLoaderUtils;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Copies Jupiter leaf descriptors for retry without mutating final fields, preserving the original
 * invocation state and discovery display name.
 */
final class JupiterDescriptorConstructor {
  private static final Logger LOGGER = LoggerFactory.getLogger(JupiterDescriptorConstructor.class);
  private static final String PACKAGE = "org.junit.jupiter.engine.descriptor.";
  private static final String JUPITER_TEST_DESCRIPTOR = PACKAGE + "JupiterTestDescriptor";
  private static final String METHOD = PACKAGE + "TestMethodTestDescriptor";
  private static final String TEMPLATE = PACKAGE + "TestTemplateInvocationTestDescriptor";
  private static final String DYNAMIC = PACKAGE + "DynamicTestTestDescriptor";

  private static final MethodHandles HANDLES =
      new MethodHandles(ClassLoaderUtils.getDefaultClassLoader());

  /** {@code JupiterTestDescriptor#withUniqueId(UnaryOperator<UniqueId>)} (5.13+) */
  private static final MethodHandle WITH_UNIQUE_ID =
      HANDLES.method(JUPITER_TEST_DESCRIPTOR, "withUniqueId", UnaryOperator.class);

  private static final MethodHandle TEST_CLASS =
      HANDLES.method(PACKAGE + "MethodBasedTestDescriptor", "getTestClass");

  private static final MethodHandle TEST_METHOD =
      HANDLES.method(PACKAGE + "MethodBasedTestDescriptor", "getTestMethod");

  private static final MethodHandle CONFIGURATION =
      HANDLES.privateFieldGetter(JUPITER_TEST_DESCRIPTOR, "configuration");

  private static final MethodHandle INTERCEPTOR =
      HANDLES.privateFieldGetter(METHOD, "interceptorCall");

  private static final JupiterDescriptorConstructor METHOD_COPY =
      new JupiterDescriptorConstructor(
          METHOD,
          HANDLES.method(AbstractTestDescriptor.class, "getDisplayName"),
          TEST_CLASS,
          TEST_METHOD);

  private static final MethodHandle INVOCATION_CONTEXT =
      HANDLES.privateFieldGetter(TEMPLATE, "invocationContext");

  private static final JupiterDescriptorConstructor TEMPLATE_COPY =
      new JupiterDescriptorConstructor(
          TEMPLATE,
          TEST_CLASS,
          TEST_METHOD,
          INVOCATION_CONTEXT,
          HANDLES.privateFieldGetter(TEMPLATE, "index"));

  private static final MethodHandle DYNAMIC_TEST =
      HANDLES.privateFieldGetter(DYNAMIC, "dynamicTest");

  private static final JupiterDescriptorConstructor DYNAMIC_COPY =
      new JupiterDescriptorConstructor(
          DYNAMIC,
          HANDLES.privateFieldGetter(PACKAGE + "DynamicNodeTestDescriptor", "index"),
          DYNAMIC_TEST,
          HANDLES.privateFieldGetter(AbstractTestDescriptor.class, "source"));

  private final MethodHandle constructor;
  private final List<MethodHandle> getters;

  private JupiterDescriptorConstructor(String type, MethodHandle... required) {
    getters = new ArrayList<>(Arrays.asList(required));
    // Jupiter added the configuration argument in 5.4 and the method interceptor in 5.5.
    if (CONFIGURATION != null) {
      getters.add(CONFIGURATION);
    }

    if (METHOD.equals(type) && INTERCEPTOR != null) {
      getters.add(INTERCEPTOR);
    }

    Class<?>[] parameters = new Class<?>[1 + getters.size()];
    parameters[0] = UniqueId.class;
    for (int i = 0; i < getters.size(); i++) {
      MethodHandle getter = getters.get(i);
      if (getter == null) {
        constructor = null;
        return;
      }
      parameters[i + 1] = getter.type().returnType();
    }
    constructor = HANDLES.constructor(type, parameters);
  }

  private boolean isAvailable() {
    return constructor != null;
  }

  static boolean canCopy(TestDescriptor original) {
    String type = original.getClass().getName();
    if (TEMPLATE.equals(type)) {
      return (TEMPLATE_COPY.isAvailable() && hasNonNullField(INVOCATION_CONTEXT, original))
          || WITH_UNIQUE_ID != null;
    }
    if (WITH_UNIQUE_ID != null) {
      return true;
    }
    switch (type) {
      case METHOD:
        return METHOD_COPY.isAvailable();
      case DYNAMIC:
        return DYNAMIC_COPY.isAvailable() && hasNonNullField(DYNAMIC_TEST, original);
      default:
        return false;
    }
  }

  @Nullable
  static TestDescriptor copy(TestDescriptor original, UniqueId id) {
    String type = original.getClass().getName();
    try {
      // withUniqueId calls the template's display name provider again, which can change the
      // parameters reported for the same invocation. Prefer constructor reconstruction with a
      // proxied display name, falling back to withUniqueId only if the constructor is unavailable.
      if (TEMPLATE.equals(type)) {
        if (TEMPLATE_COPY.isAvailable()) {
          TestDescriptor copy = TEMPLATE_COPY.newDescriptor(original, id);
          if (copy != null) {
            return copy;
          }
        }
        if (WITH_UNIQUE_ID != null) {
          UnaryOperator<UniqueId> replaceId = ignored -> id;
          return (TestDescriptor) WITH_UNIQUE_ID.invokeWithArguments(original, replaceId);
        }
        return null;
      }
      if (WITH_UNIQUE_ID != null) {
        UnaryOperator<UniqueId> replaceId = ignored -> id;
        return (TestDescriptor) WITH_UNIQUE_ID.invokeWithArguments(original, replaceId);
      }
      switch (type) {
        case METHOD:
          return METHOD_COPY.newDescriptor(original, id);
        case DYNAMIC:
          return DYNAMIC_COPY.newDescriptor(original, id);
        default:
          return null;
      }
    } catch (Throwable failure) {
      LOGGER.debug(
          LogCollector.EXCLUDE_TELEMETRY,
          "Could not copy Jupiter retry descriptor ({})",
          failure.getClass().getName(),
          failure);
      return null;
    }
  }

  private static boolean hasNonNullField(@Nullable MethodHandle getter, TestDescriptor original) {
    if (getter == null) {
      return false;
    }
    try {
      return getter.invoke(original) != null;
    } catch (Throwable failure) {
      return false;
    }
  }

  @Nullable
  private TestDescriptor newDescriptor(TestDescriptor original, UniqueId id) throws Throwable {
    if (constructor == null) {
      return null;
    }

    Object[] arguments = new Object[1 + getters.size()];
    arguments[0] = id;
    for (int i = 0; i < getters.size(); i++) {
      MethodHandle getter = getters.get(i);
      Object value = getter.invoke(original);
      if (getter == INVOCATION_CONTEXT) {
        if (value == null) {
          return null;
        }
        value = RetryInvocationContext.wrap(value, original.getDisplayName());
      } else if (getter == DYNAMIC_TEST && value == null) {
        return null;
      }
      arguments[i + 1] = value;
    }
    return (TestDescriptor) constructor.invokeWithArguments(arguments);
  }

  /** Keep the name computed at discovery while letting the engine use the original extensions. */
  private static final class RetryInvocationContext implements InvocationHandler {
    private final Object delegate;
    private final String displayName;

    private RetryInvocationContext(Object delegate, String displayName) {
      this.delegate = delegate;
      this.displayName = displayName;
    }

    static Object wrap(Object context, String displayName) {
      if (Proxy.isProxyClass(context.getClass())
          && Proxy.getInvocationHandler(context) instanceof RetryInvocationContext) {
        return context;
      }
      // This instrumentation also runs with engines that do not have the Jupiter API.
      Class<?> contextType = INVOCATION_CONTEXT.type().returnType();
      return Proxy.newProxyInstance(
          contextType.getClassLoader(),
          new Class<?>[] {contextType},
          new RetryInvocationContext(context, displayName));
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      if ("getDisplayName".equals(method.getName())) {
        return displayName;
      }
      if ("equals".equals(method.getName())) {
        return proxy == args[0];
      }
      if ("hashCode".equals(method.getName())) {
        return System.identityHashCode(proxy);
      }
      try {
        return method.invoke(delegate, args);
      } catch (InvocationTargetException e) {
        throw e.getCause();
      }
    }
  }
}
