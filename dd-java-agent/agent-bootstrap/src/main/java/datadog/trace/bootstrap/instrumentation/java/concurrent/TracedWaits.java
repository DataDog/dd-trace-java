// Copyright 2026 Datadog, Inc.
package datadog.trace.bootstrap.instrumentation.java.concurrent;

import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.LogicalTraceState;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;

/**
 * Brackets a wait of a sampled critical-path-analysis task and reports it as a TaskBlock that names
 * the waiting task and, when known, the task that ended the wait. The owned TaskBlock producers
 * never cover such a thread, because it runs inside a span. A thread that runs no sampled task pays
 * one {@link LogicalTasks#mayRunSampledTask} read and allocates nothing.
 */
public final class TracedWaits {
  /** Waits shorter than this are lock handoffs, which the profiler does not record either. */
  static final long MIN_WAIT_NANOS = 1_000_000L;

  private TracedWaits() {}

  /** The task a thread waits in, and when it started to wait. */
  public static final class Wait {
    final int taskId;
    final long localRootSpanId;
    final long startNanos;
    // the trace whose budget the TaskBlock spends; null only for a test wait, which spends none
    final LogicalTraceState trace;

    Wait(int taskId, long localRootSpanId, long startNanos) {
      this(taskId, localRootSpanId, startNanos, null);
    }

    Wait(int taskId, long localRootSpanId, long startNanos, LogicalTraceState trace) {
      this.taskId = taskId;
      this.localRootSpanId = localRootSpanId;
      this.startNanos = startNanos;
      this.trace = trace;
    }
  }

  /**
   * Starts a wait of the calling thread.
   *
   * @return the wait to pass to {@link #exit}, or {@code null} when the thread runs no sampled task
   *     with a recorded id, or the profiler does not take traced waits
   */
  public static Wait enter() {
    return LogicalTasks.mayRunSampledTask() ? enter(AgentTracer.get().getProfilingContext()) : null;
  }

  static Wait enter(ProfilingContextIntegration profiling) {
    if (profiling == null
        || !LogicalTasks.mayRunSampledTask()
        || !profiling.isTracedTaskBlockEnabled()) {
      return null;
    }
    LogicalTask task = LogicalTasks.currentTask();
    int taskId = task == null ? 0 : task.id();
    if (taskId <= 0) {
      return null; // a pending task has no id yet: the backend could not join the wait
    }
    LogicalTraceState trace = task.trace();
    return new Wait(taskId, trace.localRootSpanId, System.nanoTime(), trace);
  }

  /** Ends a wait that nothing is known to have ended: {@link #exit(Wait, int, long, Unblocker)}. */
  public static void exit(Wait wait, int state, long blocker) {
    exit(wait, state, blocker, null);
  }

  static void exit(ProfilingContextIntegration profiling, Wait wait, int state, long blocker) {
    exit(profiling, wait, state, blocker, null);
  }

  /**
   * Ends a wait {@link #enter} started and reports it when it lasted at least a millisecond and the
   * trace budget has a slot for it, like every other CPA event of the trace.
   *
   * @param unblocker the task and span that ended the wait, or {@code null} for none (a timeout, an
   *     interrupt); a park that a thread outside the trace unparked reports {@link
   *     ProfilingContextIntegration#UNBLOCKED_OUTSIDE_TRACE}
   */
  static void exit(Wait wait, int state, long blocker, Unblocker unblocker) {
    if (wait != null) {
      exit(AgentTracer.get().getProfilingContext(), wait, state, blocker, unblocker);
    }
  }

  static void exit(
      ProfilingContextIntegration profiling,
      Wait wait,
      int state,
      long blocker,
      Unblocker unblocker) {
    if (wait == null || profiling == null) {
      return;
    }
    long elapsed = System.nanoTime() - wait.startNanos;
    if (elapsed < MIN_WAIT_NANOS) {
      return;
    }
    try {
      if (wait.trace != null && !wait.trace.tryEmitEvent()) {
        return;
      }
      boolean sameTrace = unblocker != null && unblocker.localRootSpanId == wait.localRootSpanId;
      // a task that wakes itself links nothing; a thread outside the trace ended a park only
      boolean linked = sameTrace && unblocker.taskId > 0 && unblocker.taskId != wait.taskId;
      boolean outside =
          unblocker != null && !sameTrace && state == ProfilingContextIntegration.TRACED_WAIT_PARK;
      profiling.recordTracedTaskBlock(
          state,
          elapsed,
          blocker,
          unblocker == null ? 0L : unblocker.spanId,
          wait.taskId,
          linked
              ? unblocker.taskId
              : outside ? ProfilingContextIntegration.UNBLOCKED_OUTSIDE_TRACE : 0);
    } catch (Throwable ignored) {
      // runs inside application code: a profiler failure must not reach it
    }
  }

  /** The task and span whose unpark ended a traced park. */
  static final class Unblocker {
    final long spanId;
    final long localRootSpanId;
    final int taskId;

    Unblocker(long spanId, long localRootSpanId, int taskId) {
      this.spanId = spanId;
      this.localRootSpanId = localRootSpanId;
      this.taskId = taskId;
    }

    /** The calling thread's sampled task as an unblocker, or {@code null} when it runs none. */
    static Unblocker ofCurrentTask(long spanId) {
      if (!LogicalTasks.mayRunSampledTask()) {
        return null;
      }
      LogicalTask task = LogicalTasks.currentTask();
      int taskId = task == null ? 0 : task.id();
      return taskId <= 0 ? null : new Unblocker(spanId, task.trace().localRootSpanId, taskId);
    }
  }
}
