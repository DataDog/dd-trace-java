package datadog.trace.core;

import datadog.trace.core.scopemanager.ContextManagerInstaller;
import datadog.trace.core.scopemanager.ContinuableScopeManager;

/** Bridge to the shared legacy context manager for existing scope tests. */
public class ScopeManagerTestBridge {
  public static ContinuableScopeManager getScopeManager(CoreTracer tracer) {
    return ContextManagerInstaller.legacyScopeManager();
  }
}
