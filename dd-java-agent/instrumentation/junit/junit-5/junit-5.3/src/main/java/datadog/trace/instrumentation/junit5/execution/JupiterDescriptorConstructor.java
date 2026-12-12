package datadog.trace.instrumentation.junit5.execution;

import datadog.trace.util.MethodHandles;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.annotation.Nullable;
import org.junit.platform.commons.util.ClassLoaderUtils;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;

/** Rebuilds template invocations on all Jupiter versions and other leaves before Jupiter 5.13. */
final class JupiterDescriptorConstructor {
  private static final String PACKAGE = "org.junit.jupiter.engine.descriptor.";
  private static final String METHOD = PACKAGE + "TestMethodTestDescriptor";
  static final String TEMPLATE = PACKAGE + "TestTemplateInvocationTestDescriptor";
  private static final String DYNAMIC = PACKAGE + "DynamicTestTestDescriptor";

  private static final MethodHandles HANDLES =
      new MethodHandles(ClassLoaderUtils.getDefaultClassLoader());

  private static final MethodHandle TEST_CLASS =
      HANDLES.method(PACKAGE + "MethodBasedTestDescriptor", "getTestClass");

  private static final MethodHandle TEST_METHOD =
      HANDLES.method(PACKAGE + "MethodBasedTestDescriptor", "getTestMethod");

  private static final MethodHandle CONFIGURATION =
      HANDLES.privateFieldGetter(PACKAGE + "JupiterTestDescriptor", "configuration");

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

  private static final JupiterDescriptorConstructor DYNAMIC_COPY =
      new JupiterDescriptorConstructor(
          DYNAMIC,
          HANDLES.privateFieldGetter(PACKAGE + "DynamicNodeTestDescriptor", "index"),
          HANDLES.privateFieldGetter(DYNAMIC, "dynamicTest"),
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

  @Nullable
  static TestDescriptor copy(TestDescriptor original, UniqueId id) {
    switch (original.getClass().getName()) {
      case METHOD:
        return METHOD_COPY.newDescriptor(original, id);
      case TEMPLATE:
        return TEMPLATE_COPY.newDescriptor(original, id);
      case DYNAMIC:
        return DYNAMIC_COPY.newDescriptor(original, id);
      default:
        return null;
    }
  }

  @Nullable
  private TestDescriptor newDescriptor(TestDescriptor original, UniqueId id) {
    if (constructor == null) {
      return null;
    }

    Object[] arguments = new Object[1 + getters.size()];
    arguments[0] = id;
    for (int i = 0; i < getters.size(); i++) {
      MethodHandle getter = getters.get(i);
      Object value = HANDLES.invoke(getter, original);
      if (getter == INVOCATION_CONTEXT) {
        if (value == null) {
          return null;
        }
        try {
          value = RetryInvocationContext.wrap(value, original.getDisplayName());
        } catch (SecurityException denied) {
          return null;
        }
      }
      arguments[i + 1] = value;
    }
    return HANDLES.invoke(constructor, arguments);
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
      if (method.getName().equals("getDisplayName")) {
        return displayName;
      }
      if (method.getName().equals("equals")) {
        return proxy == args[0];
      }
      if (method.getName().equals("hashCode")) {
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
