package datadog.trace.bootstrap.instrumentation.api;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Records CPA events; every {@link #currentTicks()} call returns the next tick. */
final class RecordingLogicalTaskSink implements LogicalTaskSink {
  final AtomicLong ticks = new AtomicLong(100);
  // per event: localRootSpanId, spanId, taskId, taskType, poolId, ready, start, end, flags
  final List<Object[]> tasks = new ArrayList<>();
  // the name of the thread that wrote each event of tasks, in the same order
  final List<String> taskThreads = new ArrayList<>();
  final List<long[]> edges = new ArrayList<>();
  final List<Integer> taskIds = new ArrayList<>();
  // the tick of each edge sent with one, in the order of edges; -1 for an edge sent without
  final List<Long> edgeTicks = new ArrayList<>();
  // whether this sink keeps the tick of an edge sent late
  boolean keepsEdgeTicks;
  // "suspend" / "resume" per wait hook call
  final List<String> waits = new ArrayList<>();

  @Override
  public long currentTicks() {
    return ticks.incrementAndGet();
  }

  @Override
  public synchronized void setCurrentTaskId(int taskId) {
    taskIds.add(taskId);
  }

  @Override
  public synchronized void suspendActiveRoot() {
    waits.add("suspend");
  }

  @Override
  public synchronized void resumeActiveRoot() {
    waits.add("resume");
  }

  @Override
  public synchronized void recordLogicalTask(
      long localRootSpanId,
      long spanId,
      int taskId,
      String taskType,
      String poolId,
      long readyTicks,
      long startTicks,
      long endTicks,
      byte flags) {
    tasks.add(
        new Object[] {
          localRootSpanId, spanId, taskId, taskType, poolId, readyTicks, startTicks, endTicks, flags
        });
    taskThreads.add(Thread.currentThread().getName());
  }

  @Override
  public synchronized void recordLogicalEdge(
      long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
    edges.add(new long[] {localRootSpanId, fromTaskId, toTaskId, kind});
    edgeTicks.add(-1L);
  }

  @Override
  public synchronized void recordLogicalEdge(
      long localRootSpanId, int fromTaskId, int toTaskId, byte kind, long ticks) {
    edges.add(new long[] {localRootSpanId, fromTaskId, toTaskId, kind});
    edgeTicks.add(ticks);
  }

  @Override
  public boolean supportsEdgeTicks() {
    return keepsEdgeTicks;
  }
}
