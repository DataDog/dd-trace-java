package datadog.trace.core;

import datadog.trace.core.scopemanager.ContinuableScopeManager;
import datadog.trace.core.scopemanager.LegacyContextManager;

/** Bridge to the shared legacy context manager for existing scope tests. */
public class ScopeManagerTestBridge {
  public static ContinuableScopeManager getScopeManager(CoreTracer tracer) {
    return LegacyContextManager.get();
  }
}
