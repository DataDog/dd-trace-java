package datadog.trace.core.scopemanager;

import datadog.context.ContextManager;
import datadog.trace.api.Config;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import datadog.trace.core.monitor.HealthMetrics;
import java.util.concurrent.atomic.AtomicReference;

/** Installs the process-wide context manager independently of tracer registration. */
public final class ContextManagerInstaller {
  private static final AtomicReference<Configuration> CONFIGURATION = new AtomicReference<>();

  private ContextManagerInstaller() {}

  /** Installs a manager before the first Context API operation. Repeated calls preserve it. */
  public static void install() {
    // Preserve the migration's existing manager selection, including swap-based instrumentation.
    ContextManager.register(legacyScopeManager());
  }

  /** Installs a manager using the embedding application's configuration. */
  public static void install(Config config) {
    CONFIGURATION.compareAndSet(null, new Configuration(config, null));
    install();
  }

  /** Returns the shared manager for legacy scope operations and scope listener registration. */
  public static ContinuableScopeManager legacyScopeManager() {
    return GlobalManager.TEST_MANAGER == null
        ? GlobalManager.INSTANCE
        : GlobalManager.TEST_MANAGER.get();
  }

  /**
   * Binds the tracer's scope services before publishing the tracer, without taking lifecycle
   * ownership. Tests must quiesce existing tracing work before rebinding.
   */
  public static void bind(HealthMetrics metrics, ProfilingContextIntegration integration) {
    ContinuableScopeManager.healthMetrics = metrics;
    ContinuableScopeManager.profilingContextIntegration = integration;
  }

  /** Replaces the manager only in a JVM configured for testing before singleton initialization. */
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
    CONFIGURATION.compareAndSet(
        null, new Configuration(Config.get(), new AtomicReference<>(manager)));
    AtomicReference<ContinuableScopeManager> testManager = GlobalManager.TEST_MANAGER;
    if (testManager == null) {
      throw new IllegalStateException(
          "Testing must be configured before context manager installation");
    }
    bind(HealthMetrics.NO_OP, integration);
    testManager.set(manager);
    ContextManager.register(manager);
  }

  private static Configuration configuration() {
    if (CONFIGURATION.get() == null) {
      CONFIGURATION.compareAndSet(null, new Configuration(Config.get(), null));
    }
    return CONFIGURATION.get();
  }

  private static final class Configuration {
    final Config config;
    final AtomicReference<ContinuableScopeManager> testManager;

    Configuration(Config config, AtomicReference<ContinuableScopeManager> testManager) {
      this.config = config;
      this.testManager = testManager;
    }
  }

  private static final class GlobalManager {
    static final AtomicReference<ContinuableScopeManager> TEST_MANAGER;
    static final ContinuableScopeManager INSTANCE;

    static {
      Configuration configuration = configuration();
      TEST_MANAGER = configuration.testManager;
      // Production keeps a final instance. Only tests read a replaceable reference.
      INSTANCE =
          TEST_MANAGER == null
              ? new ContinuableScopeManager(
                  configuration.config.getScopeDepthLimit(),
                  configuration.config.isScopeStrictMode())
              : null;
    }
  }
}
