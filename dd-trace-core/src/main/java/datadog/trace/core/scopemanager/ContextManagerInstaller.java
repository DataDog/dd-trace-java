package datadog.trace.core.scopemanager;

import datadog.context.ContextManager;
import datadog.trace.api.Config;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import datadog.trace.core.monitor.HealthMetrics;

/** Installs the process-wide context manager independently of tracer registration. */
public final class ContextManagerInstaller {
  private static final Object INSTALL_LOCK = new Object();
  // Initialized before tracer publication. The Context API retains its own final manager reference.
  private static ContinuableScopeManager scopeManager;

  private ContextManagerInstaller() {}

  /** Installs a manager before the first Context API operation. Repeated calls preserve it. */
  public static void install() {
    install(Config.get());
  }

  /** Installs a manager using the embedding application's configuration. */
  public static void install(Config config) {
    ContextManager.register(initialize(config));
  }

  /** Returns the shared manager for legacy scope operations and scope listener registration. */
  public static ContinuableScopeManager legacyScopeManager() {
    ContinuableScopeManager manager = scopeManager;
    return manager != null ? manager : initialize(Config.get());
  }

  private static ContinuableScopeManager initialize(Config config) {
    synchronized (INSTALL_LOCK) {
      if (scopeManager == null) {
        scopeManager =
            new ContinuableScopeManager(config.getScopeDepthLimit(), config.isScopeStrictMode());
      }
      return scopeManager;
    }
  }

  /**
   * Binds the tracer's scope services before publishing the tracer, without taking lifecycle
   * ownership. Tests must quiesce existing tracing work before rebinding.
   */
  public static void bind(HealthMetrics metrics, ProfilingContextIntegration integration) {
    ContinuableScopeManager.healthMetrics = metrics;
    ContinuableScopeManager.profilingContextIntegration = integration;
  }

  /** Replaces the manager only when Context API testing is enabled. */
  @VisibleForTesting
  public static void registerForTesting(ContinuableScopeManager manager) {
    registerForTesting(manager, ProfilingContextIntegration.NoOp.INSTANCE);
  }

  /** Replaces the test manager and its global bindings after existing tracing work has quiesced. */
  @VisibleForTesting
  public static void registerForTesting(
      ContinuableScopeManager manager, ProfilingContextIntegration integration) {
    if (!ContextManager.allowTesting()) {
      throw new IllegalStateException("Context manager testing must be enabled before first use");
    }
    synchronized (INSTALL_LOCK) {
      bind(HealthMetrics.NO_OP, integration);
      scopeManager = manager;
      ContextManager.register(manager);
    }
  }
}
