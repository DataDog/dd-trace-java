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

  /** Initial span-link target, used until valid injected metadata is available. */
  private final DatabricksParentContext databricksContext;

  private DatabricksParentContext injectedParent;
  private Properties injectedProperties;

  /** Synthetic parent for children of the span built at close. */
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
      int currentExecutorCount) {
    this.key = key;
    this.databricksContext = databricksContext;
    this.spanContext = new PredeterminedTraceIdContext(traceId, spanId);
    this.firstJobProperties = firstJobProperties;
    this.injectedParent = key.injectedParent;
    this.injectedProperties = key.injectedParent != null ? firstJobProperties : null;
    this.rollup = new SparkApplicationRollup(currentExecutorCount);
    this.firstActivityMs = firstActivityMs;
    this.lastActivityMs = firstActivityMs;
  }

  /** Adopts the first valid injected context without changing the preallocated span IDs. */
  void adoptInjectedParent(DatabricksParentContext parent, Properties properties) {
    if (injectedParent == null && parent != null) {
      injectedParent = parent;
      injectedProperties = properties;
    }
  }

  DatabricksParentContext injectedParent() {
    return injectedParent;
  }

  DatabricksParentContext linkContext() {
    return injectedParent != null ? injectedParent : databricksContext;
  }

  Properties applicationProperties() {
    return injectedProperties != null ? injectedProperties : firstJobProperties;
  }

  /** Moves the last activity time forward to {@code timeMs}, never backwards. */
  void touch(long timeMs) {
    lastActivityMs = Math.max(lastActivityMs, timeMs);
  }

  /** Moves the first activity time back to {@code timeMs}, never forwards. */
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
