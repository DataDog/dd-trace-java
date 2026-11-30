package datadog.trace.bootstrap.instrumentation.api;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * CPA state of one sampled local trace; unsampled traces have none. Emission stops once {@link
 * #budget} or {@link #deadlineNanos} runs out, bounding a trace whose context leaks.
 */
public final class LogicalTraceState {
  /** Task id of the local root span's task. */
  public static final int ROOT_TASK_ID = 1;

  /** The anchor is ready when the local root span starts. */
  private static final byte ANCHOR_FLAGS =
      (byte) (LogicalTaskSink.ANCHOR | LogicalTaskSink.READY_KNOWN);

  public final long localRootSpanId;

  /** {@link System#nanoTime()} after which nothing is emitted. */
  public final long deadlineNanos;

  /** Remaining events; the root anchor uses a reserved slot so a full budget still closes. */
  final AtomicInteger budget;

  /** Last minted task id; ids are per-trace and monotonic from {@link #ROOT_TASK_ID}. */
  final AtomicInteger nextTaskId = new AtomicInteger(ROOT_TASK_ID);

  final LogicalTaskSink sink;
  final long rootStartTicks;
  final LogicalTask rootTask;
  private final AtomicBoolean rootEmitted = new AtomicBoolean();

  LogicalTraceState(
      LogicalTaskSink sink,
      long localRootSpanId,
      long deadlineNanos,
      int budget,
      long rootStartTicks) {
    this.sink = sink;
    this.localRootSpanId = localRootSpanId;
    this.deadlineNanos = deadlineNanos;
    this.budget = new AtomicInteger(budget);
    this.rootStartTicks = rootStartTicks;
    this.rootTask = LogicalTask.root(this);
    LogicalTasks.onTraceStarted();
  }

  /** Consumes one budget slot; returns whether the caller may emit one event. */
  boolean tryEmit() {
    return budget.decrementAndGet() > 0 && System.nanoTime() < deadlineNanos;
  }

  /** Returns whether a later {@link #tryEmit()} can still succeed. */
  boolean isLive() {
    return budget.get() > 1 && System.nanoTime() < deadlineNanos;
  }

  int mintTaskId() {
    return nextTaskId.incrementAndGet();
  }

  /** Returns the root task; it has id {@link #ROOT_TASK_ID}. */
  public LogicalTask rootTask() {
    return rootTask;
  }

  /**
   * Emits the root task's {@link LogicalTaskSink#ANCHOR} once, spanning local root span start to
   * {@code endTicks}; its active time comes from its segments. A {@code completerTaskId} other than
   * the root first gets a COMPLETE edge into the root. Anchor and edge are the critical-path sink,
   * so they bypass the regular budget but not the deadline.
   */
  boolean emitRoot(long spanId, String taskType, int completerTaskId, long endTicks) {
    if (!rootEmitted.compareAndSet(false, true)) {
      return false;
    }
    LogicalTasks.onTraceFinished();
    if (System.nanoTime() >= deadlineNanos) {
      return false;
    }
    if (completerTaskId > ROOT_TASK_ID) {
      sink.recordLogicalEdge(
          localRootSpanId, completerTaskId, ROOT_TASK_ID, LogicalTaskSink.COMPLETE);
    }
    sink.recordLogicalTask(
        localRootSpanId,
        spanId,
        ROOT_TASK_ID,
        taskType,
        "",
        rootStartTicks,
        rootStartTicks,
        endTicks,
        ANCHOR_FLAGS);
    return true;
  }

  /** Emits one edge of this trace when the budget allows it; a 0 source is an external input. */
  public void emitEdge(int fromTaskId, int toTaskId, byte kind) {
    if (tryEmit()) {
      sink.recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind);
    }
  }
}
