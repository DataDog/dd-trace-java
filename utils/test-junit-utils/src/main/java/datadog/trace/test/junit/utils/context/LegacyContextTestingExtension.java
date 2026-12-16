package datadog.trace.test.junit.utils.context;

import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.lang.reflect.Field;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/** JUnit 5 extension that decides whether to register the legacy approach to managing contexts. */
@SuppressForbidden
public class LegacyContextTestingExtension
    implements BeforeAllCallback, BeforeEachCallback, AfterAllCallback {
  private static final String CONTEXT_MANAGER = "datadog.context.ContextManager";
  private static final String LEGACY_MANAGER =
      "datadog.trace.core.scopemanager.ContinuableScopeManager";
  private static final String LEGACY_CONTEXT_MANAGER =
      "datadog.trace.core.scopemanager.LegacyContextManager";
  private static final Object NO_MANAGER = new Object();
  private static final String[] GLOBAL_BINDINGS = {"healthMetrics", "profilingContextIntegration"};
  private static final ExtensionContext.Namespace NAMESPACE =
      ExtensionContext.Namespace.create(LegacyContextTestingExtension.class);

  @Override
  public void beforeAll(ExtensionContext context) {
    try {
      Field customManager =
          Class.forName("datadog.context.ContextProviders").getDeclaredField("customManager");
      customManager.setAccessible(true);
      Object previous = customManager.get(null);
      context.getStore(NAMESPACE).put("previous", previous != null ? previous : NO_MANAGER);
    } catch (ClassNotFoundException ignored) {
      context.getStore(NAMESPACE).put("previous", NO_MANAGER);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Unable to save the previous test context manager", e);
    }
    try {
      for (String name : GLOBAL_BINDINGS) {
        context.getStore(NAMESPACE).put(name, globalBinding(name).get(null));
      }
    } catch (ClassNotFoundException ignored) {
      // The core bindings are optional for this extension.
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Unable to save the previous test context bindings", e);
    }
    install();
  }

  @Override
  public void beforeEach(ExtensionContext context) {
    install();
  }

  @Override
  public void afterAll(ExtensionContext context) throws ReflectiveOperationException {
    try {
      Object previous = context.getStore(NAMESPACE).remove("previous");
      if (previous != null && previous != NO_MANAGER) {
        try {
          Class<?> legacyManager = Class.forName(LEGACY_MANAGER);
          if (legacyManager.isInstance(previous)) {
            registerLegacyManager(legacyManager, previous);
            return;
          }
        } catch (ClassNotFoundException ignored) {
          // Non-core modules only need to restore the context provider.
        }
        registerContextManager(previous);
      } else {
        try {
          Class.forName(CONTEXT_MANAGER).getMethod("allowTesting").invoke(null);
        } catch (ClassNotFoundException ignored) {
          // The context API is optional for this extension.
        }
      }
    } finally {
      for (String name : GLOBAL_BINDINGS) {
        Object previous = context.getStore(NAMESPACE).remove(name);
        if (previous != null) {
          globalBinding(name).set(null, previous);
        }
      }
    }
  }

  private static Field globalBinding(String name) throws ReflectiveOperationException {
    Field field = Class.forName(LEGACY_MANAGER).getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static void install() {
    try {
      Class.forName(CONTEXT_MANAGER).getMethod("allowTesting").invoke(null);
      Class<?> managerClass = Class.forName(LEGACY_MANAGER);
      Class<?> configClass = Class.forName("datadog.trace.api.Config");
      Object config = configClass.getMethod("get").invoke(null);
      Object manager =
          managerClass
              .getConstructor(int.class, boolean.class)
              .newInstance(
                  configClass.getMethod("getScopeDepthLimit").invoke(config),
                  configClass.getMethod("isScopeStrictMode").invoke(config));
      registerLegacyManager(managerClass, manager);
    } catch (ClassNotFoundException ignore) {
      // Modules without trace-core use the default manager or register their own test manager.
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(
          "Unable to install the legacy context manager for testing", e);
    }
  }

  private static void registerLegacyManager(Class<?> managerClass, Object manager)
      throws ReflectiveOperationException {
    Class.forName(LEGACY_CONTEXT_MANAGER)
        .getMethod("registerForTesting", managerClass)
        .invoke(null, manager);
  }

  /** Registers an explicit test manager, including in modules that do not depend on trace-core. */
  public static <T> T registerContextManager(T manager) {
    try {
      Class<?> managerClass = Class.forName(CONTEXT_MANAGER);
      if (!Boolean.TRUE.equals(managerClass.getMethod("allowTesting").invoke(null))) {
        throw new IllegalStateException("Context manager testing must be enabled before first use");
      }
      managerClass.getMethod("register", managerClass).invoke(null, manager);
      return manager;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Unable to register the test context manager", e);
    }
  }
}
