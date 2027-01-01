package datadog.trace.instrumentation.spark;

import datadog.trace.api.DDTraceId;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.api.sampling.PrioritySampling;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTraceCollector;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import java.util.Map;

/**
 * Span context with a predetermined trace ID. A span ID of 0 makes it a root context; a non-zero
 * span ID makes it a synthetic parent for children of a span that is built later with that ID.
 */
public class PredeterminedTraceIdContext implements AgentSpanContext {
  private final DDTraceId traceId;
  private final long spanId;

  /**
   * Root context: span ID 0.
   */
  public PredeterminedTraceIdContext(DDTraceId traceId) {
    this(traceId, 0);
  }

  /**
   * Synthetic parent context for children of a span later built with {@code spanId}.
   */
  public PredeterminedTraceIdContext(DDTraceId traceId, long spanId) {
    this.traceId = traceId;
    this.spanId = spanId;
  }

  @Override
  public DDTraceId getTraceId() {
    return this.traceId;
  }

  @Override
  public long getSpanId() {
    return this.spanId;
  }

  @Override
  public AgentTraceCollector getTraceCollector() {
    return AgentTracer.NoopAgentTraceCollector.INSTANCE;
  }

  @Override
  public int getSamplingPriority() {
    return PrioritySampling.USER_KEEP;
  }

  @Override
  public Iterable<Map.Entry<String, String>> baggageItems() {
    return null;
  }

  @Override
  public PathwayContext getPathwayContext() {
    return null;
  }

  @Override
  public boolean isRemote() {
    return false;
  }
}
