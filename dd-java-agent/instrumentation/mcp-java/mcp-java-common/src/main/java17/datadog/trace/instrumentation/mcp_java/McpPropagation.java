package datadog.trace.instrumentation.mcp_java;

import datadog.context.Context;
import datadog.context.propagation.Propagators;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public final class McpPropagation {
  private McpPropagation() {}

  public static Map<String, String> inject() {
    if (!Config.get().isMcpDistributedTracingEnabled() || AgentTracer.activeSpan() == null) {
      return Collections.emptyMap();
    }
    Map<String, String> headers = new LinkedHashMap<>();
    Propagators.defaultPropagator().inject(Context.current(), headers, Map::put);
    return headers;
  }

  public static AgentSpanContext extract(Object traceContextObj) {
    if (!Config.get().isMcpDistributedTracingEnabled() || !(traceContextObj instanceof Map<?, ?>)) {
      return null;
    }
    Map<?, ?> rawMap = (Map<?, ?>) traceContextObj;
    if (rawMap.isEmpty()) {
      return null;
    }
    Map<String, String> headers = new LinkedHashMap<>();
    for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
      if (entry.getKey() instanceof String && entry.getValue() instanceof String) {
        headers.put((String) entry.getKey(), (String) entry.getValue());
      }
    }
    if (headers.isEmpty()) {
      return null;
    }
    Context extracted =
        Propagators.defaultPropagator()
            .extract(Context.root(), headers, (carrier, visitor) -> carrier.forEach(visitor));
    AgentSpan extractedSpan = AgentSpan.fromContext(extracted);
    return extractedSpan != null ? extractedSpan.spanContext() : null;
  }
}
