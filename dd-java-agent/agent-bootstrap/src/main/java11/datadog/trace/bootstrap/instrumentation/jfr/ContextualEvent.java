package datadog.trace.bootstrap.instrumentation.jfr;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;

public interface ContextualEvent {

  void setContext(long localRootSpanId, long spanId);

  default void captureContext() {
    AgentSpan activeSpan = AgentSpan.current();
    if (activeSpan != null) {
      long spanId = activeSpan.getSpanId();
      AgentSpan rootSpan = activeSpan.getLocalRootSpan();
      long localRootSpanId = rootSpan == null ? spanId : rootSpan.getSpanId();
      setContext(localRootSpanId, spanId);
    }
  }
}
