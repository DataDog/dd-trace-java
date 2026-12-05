package com.datadog.profiling.ddprof;

import com.datadoghq.profiler.JavaProfiler;
import com.datadoghq.profiler.LogicalTaskBridge;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;

/** Writes CPA events through ddprof; ticks come from the clock ddprof stamps JFR events with. */
final class DatadogLogicalTaskSink implements LogicalTaskSink {
  private final JavaProfiler profiler;
  private final LogicalTaskBridge bridge;

  DatadogLogicalTaskSink(JavaProfiler profiler, LogicalTaskBridge bridge) {
    this.profiler = profiler;
    this.bridge = bridge;
  }

  @Override
  public long currentTicks() {
    return profiler.getCurrentTicks();
  }

  @Override
  public void setCurrentTaskId(int taskId) {
    bridge.setCurrentTaskId(taskId);
  }

  @Override
  public void suspendActiveRoot() {
    bridge.suspendActiveRoot();
  }

  @Override
  public void resumeActiveRoot() {
    bridge.resumeActiveRoot();
  }

  @Override
  public void recordLogicalTask(
      long localRootSpanId,
      long spanId,
      int taskId,
      String taskType,
      String poolId,
      long readyTicks,
      long startTicks,
      long endTicks,
      byte flags) {
    bridge.recordLogicalTask(
        localRootSpanId, spanId, taskId, taskType, poolId, readyTicks, startTicks, endTicks, flags);
  }

  @Override
  public void recordRootAnchor(
      long localRootSpanId,
      long spanId,
      String taskType,
      long startTicks,
      long endTicks,
      boolean budgetExhausted) {
    bridge.recordRootAnchor(
        localRootSpanId, spanId, taskType, startTicks, endTicks, budgetExhausted);
  }

  @Override
  public void recordRootAnchor(
      long localRootSpanId,
      long spanId,
      String taskType,
      long startTicks,
      long endTicks,
      boolean budgetExhausted,
      long truncatedAtTicks) {
    bridge.recordRootAnchor(
        localRootSpanId, spanId, taskType, startTicks, endTicks, budgetExhausted, truncatedAtTicks);
  }

  @Override
  public void recordLogicalEdge(long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
    bridge.recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind);
  }

  @Override
  public void recordLogicalEdgeByCompleter(
      long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
    bridge.recordLogicalEdgeByCompleter(localRootSpanId, fromTaskId, toTaskId, kind);
  }

  @Override
  public void recordLogicalEdge(
      long localRootSpanId, int fromTaskId, int toTaskId, byte kind, long ticks) {
    bridge.recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind, ticks);
  }

  @Override
  public boolean supportsEdgeTicks() {
    return bridge.isEdgeTickSupported();
  }
}
