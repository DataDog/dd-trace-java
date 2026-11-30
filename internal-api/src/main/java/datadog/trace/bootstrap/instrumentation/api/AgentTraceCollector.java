package datadog.trace.bootstrap.instrumentation.api;

import datadog.context.ContextContinuation;

public interface AgentTraceCollector {
  void registerContinuation(ContextContinuation continuation);

  void removeContinuation(ContextContinuation continuation);

  /** Returns the CPA state of this local trace, or {@code null} when it is not CPA-sampled. */
  default LogicalTraceState getLogicalTraceState() {
    return null;
  }
}
