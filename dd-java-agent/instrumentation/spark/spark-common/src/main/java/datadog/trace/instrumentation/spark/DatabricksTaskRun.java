package datadog.trace.instrumentation.spark;

import datadog.trace.api.DDTraceId;
import java.util.Properties;

/**
 * State of one Databricks task run, reported as its own {@code spark.application} span.
 *
 * <p>Not thread-safe: callers must hold the listener monitor.
 */
final class DatabricksTaskRun {
  final DatabricksTaskRunKey key;
  /**
   * Span-link target when the span is closed.
   */
  final DatabricksParentContext databricksContext;
  /**
   * Synthetic parent for children of the span built at close.
   */
  final PredeterminedTraceIdContext spanContext;
  final Properties firstJobProperties;
  final SparkApplicationRollup rollup;
  private long firstActivityMs;
  private long lastActivityMs;

  DatabricksTaskRun(
      DatabricksTaskRunKey key,
      DatabricksParentContext databricksContext,
      DDTraceId traceId,
      long spanId,
      Properties firstJobProperties,
      long firstActivityMs,
      int currentExecutorCount
  ) {
    this.key = key;
    this.databricksContext = databricksContext;
    this.spanContext = new PredeterminedTraceIdContext(traceId, spanId);
    this.firstJobProperties = firstJobProperties;
    this.rollup = new SparkApplicationRollup(currentExecutorCount);
    this.firstActivityMs = firstActivityMs;
    this.lastActivityMs = firstActivityMs;
  }

  /**
   * Moves the last activity time forward to {@code timeMs}, never backwards.
   */
  void touch(long timeMs) {
    lastActivityMs = Math.max(lastActivityMs, timeMs);
  }

  /**
   * Moves the first activity time back to {@code timeMs}, never forwards.
   */
  void extendStart(long timeMs) {
    firstActivityMs = Math.min(firstActivityMs, timeMs);
  }

  long firstActivityMs() {
    return firstActivityMs;
  }

  long lastActivityMs() {
    return lastActivityMs;
  }

  DDTraceId traceId() {
    return spanContext.getTraceId();
  }

  long spanId() {
    return spanContext.getSpanId();
  }
}
