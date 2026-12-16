package datadog.trace.core.scopemanager;

import datadog.context.ContextManager;
import datadog.trace.api.Config;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import datadog.trace.core.monitor.HealthMetrics;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Installs the process-wide context manager independently of tracer registration. */
public final class ContextManagerInstaller {
  private static final AtomicReference<Configuration> CONFIGURATION = new AtomicReference<>();

  private ContextManagerInstaller() {}

  /** Installs a manager before the first Context API operation. Repeated calls preserve it. */
  public static void install(ProfilingContextIntegration profilingContextIntegration) {
    install(Config.get(), profilingContextIntegration);
  }

  /** Installs a manager using the embedding application's configuration. */
  public static void install(
      Config config, ProfilingContextIntegration profilingContextIntegration) {
    CONFIGURATION.compareAndSet(null, new Configuration(config, profilingContextIntegration, null));
    // Preserve the migration's existing manager selection, including swap-based instrumentation.
    ContextManager.register(GlobalManager.ACCESS.get());
  }

  /** Returns the shared manager for legacy scope operations and scope listener registration. */
  public static ContinuableScopeManager legacyScopeManager() {
    return GlobalManager.ACCESS.get();
  }

  /**
   * Binds the tracer's metrics before publishing the tracer, without taking lifecycle ownership.
   * Tests must quiesce existing tracing work before rebinding.
   */
  public static void bindHealthMetrics(HealthMetrics metrics) {
    legacyScopeManager().healthMetrics = metrics;
  }

  /** Replaces the manager only in a JVM configured for testing before singleton initialization. */
  @VisibleForTesting
  public static void registerForTesting(ContinuableScopeManager manager) {
    if (!ContextManager.allowTesting()) {
      throw new IllegalStateException("Context manager testing must be enabled before first use");
    }
    CONFIGURATION.compareAndSet(
        null,
        new Configuration(
            Config.get(),
            ProfilingContextIntegration.NoOp.INSTANCE,
            new AtomicReference<>(manager)));
    AtomicReference<ContinuableScopeManager> testManager = GlobalManager.CONFIGURATION.testManager;
    if (testManager == null) {
      throw new IllegalStateException(
          "Testing must be configured before context manager installation");
    }
    testManager.set(manager);
    ContextManager.register(manager);
  }

  private static Configuration configuration() {
    if (CONFIGURATION.get() == null) {
      CONFIGURATION.compareAndSet(
          null, new Configuration(Config.get(), ProfilingContextIntegration.NoOp.INSTANCE, null));
    }
    return CONFIGURATION.get();
  }

  private static final class Configuration {
    final Config config;
    final ProfilingContextIntegration profiling;
    final AtomicReference<ContinuableScopeManager> testManager;

    Configuration(
        Config config,
        ProfilingContextIntegration profiling,
        AtomicReference<ContinuableScopeManager> testManager) {
      this.config = config;
      this.profiling = profiling;
      this.testManager = testManager;
    }
  }

  private static final class GlobalManager {
    static final Configuration CONFIGURATION = configuration();
    static final ContinuableScopeManager INSTANCE = create();
    // The production accessor captures the final instance. Only tests read a replaceable reference.
    static final Supplier<ContinuableScopeManager> ACCESS =
        CONFIGURATION.testManager == null ? () -> INSTANCE : CONFIGURATION.testManager::get;

    private static ContinuableScopeManager create() {
      if (CONFIGURATION.testManager != null) {
        return CONFIGURATION.testManager.get();
      }
      return new ContinuableScopeManager(
          CONFIGURATION.config.getScopeDepthLimit(),
          CONFIGURATION.config.isScopeStrictMode(),
          CONFIGURATION.profiling,
          HealthMetrics.NO_OP);
    }
  }
}
