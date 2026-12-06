package com.datadoghq.profiler;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

/**
 * Bridge to the package-private CPA hooks of {@link JavaProfiler}, resolved once by name so older
 * ddprof artifacts turn every call into a no-op. A {@link LinkageError} disables all hooks for the
 * JVM; no call throws to its caller, since hooks run inside application scope activation.
 */
public final class LogicalTaskBridge {
  /** Reported when CPA is requested but the loaded ddprof lacks one of the hook methods. */
  public static final String MISSING_HOOKS =
      "CPA is enabled but the loaded ddprof library does not provide the LogicalTask hooks;"
          + " CPA events are disabled.";

  /** Reported when a CPA hook exists but its native implementation fails to link. */
  public static final String MISSING_NATIVE =
      "A ddprof LogicalTask hook has no native implementation in the loaded ddprof library;"
          + " CPA events are disabled.";

  private static final MethodHandle SET_CURRENT_TASK_ID =
      findVirtual(JavaProfiler.class, "setCurrentTaskId", void.class, int.class);
  private static final MethodHandle RECORD_LOGICAL_TASK =
      findVirtual(
          JavaProfiler.class,
          "recordLogicalTask",
          void.class,
          long.class,
          long.class,
          int.class,
          String.class,
          String.class,
          long.class,
          long.class,
          long.class,
          byte.class);
  private static final MethodHandle RECORD_LOGICAL_EDGE =
      findVirtual(
          JavaProfiler.class,
          "recordLogicalEdge",
          void.class,
          long.class,
          int.class,
          int.class,
          byte.class);

  // optional: a ddprof without it stamps every edge at the write, so an edge cannot be sent late
  private static final MethodHandle RECORD_LOGICAL_EDGE_AT =
      findVirtual(
          JavaProfiler.class,
          "recordLogicalEdge",
          void.class,
          long.class,
          int.class,
          int.class,
          byte.class,
          long.class);

  // optional: a ddprof without it records every edge without a completer thread
  private static final MethodHandle RECORD_LOGICAL_EDGE_BY_COMPLETER =
      findVirtual(
          JavaProfiler.class,
          "recordLogicalEdgeByCompleter",
          void.class,
          long.class,
          int.class,
          int.class,
          byte.class);

  // optional: a ddprof that ships only the first CPA hooks lacks them
  private static final MethodHandle SUSPEND_ACTIVE_ROOT =
      findVirtual(JavaProfiler.class, "suspendActiveRoot", void.class);
  private static final MethodHandle RESUME_ACTIVE_ROOT =
      findVirtual(JavaProfiler.class, "resumeActiveRoot", void.class);

  // optional: a ddprof that ships only the first CPA hooks lacks it, and then reports no traced
  // waits
  private static final MethodHandle RECORD_TRACED_TASK_BLOCK =
      findVirtual(
          JavaProfiler.class,
          "recordTracedTaskBlock",
          boolean.class,
          int.class,
          long.class,
          long.class,
          long.class,
          int.class,
          int.class);

  // optional: a ddprof without the counter drops the refusals
  private static final MethodHandle ADD_UNPARK_STATES_REFUSED =
      findVirtual(JavaProfiler.class, "addCpaUnparkStatesRefused", void.class, long.class);

  // optional: a ddprof without it records no monitor or Object.wait waits of a task
  private static final MethodHandle SET_CPA_WAIT_ADMISSION =
      findVirtual(JavaProfiler.class, "setCpaWaitAdmission", boolean.class, IntPredicate.class);

  private static final byte FLAG_ANCHOR = 1;
  private static final byte FLAG_READY_KNOWN = 2;
  private static final byte FLAG_BUDGET_EXHAUSTED = 4;
  private static final byte FLAG_ROOT_FALLBACK = 8;
  private static final int ROOT_TASK_ID = 1;
  private static final byte FLAG_OUTSTANDING_WINDOW = 16;

  // a ddprof that accepts the flag declares this constant; an older one rejects an anchor with it
  private static final boolean BUDGET_FLAG_SUPPORTED =
      declaresField(JavaProfiler.class, "FLAG_BUDGET_EXHAUSTED");

  // a ddprof that accepts the flag declares this constant; an older one rejects a segment with it
  private static final boolean ROOT_FALLBACK_FLAG_SUPPORTED =
      declaresField(JavaProfiler.class, "FLAG_ROOT_FALLBACK");

  // a ddprof that accepts the flag declares this constant; an older one rejects a segment with it
  private static final boolean OUTSTANDING_WINDOW_FLAG_SUPPORTED =
      declaresField(JavaProfiler.class, "FLAG_OUTSTANDING_WINDOW");

  // the native library is loaded once per JVM, so one linkage failure disables every bridge
  private static volatile boolean linkageFailed;
  private static final AtomicBoolean REPORTED = new AtomicBoolean();

  private final JavaProfiler profiler;
  private final Consumer<String> unsupportedReporter;

  /**
   * @param unsupportedReporter receives {@link #MISSING_HOOKS} or {@link #MISSING_NATIVE} at most
   *     once per JVM across all bridge instances
   */
  public LogicalTaskBridge(JavaProfiler profiler, Consumer<String> unsupportedReporter) {
    this.profiler = profiler;
    this.unsupportedReporter = unsupportedReporter;
  }

  /** Returns whether all three CPA hooks resolved and none failed to link. */
  public boolean isSupported() {
    return !linkageFailed
        && SET_CURRENT_TASK_ID != null
        && RECORD_LOGICAL_TASK != null
        && RECORD_LOGICAL_EDGE != null;
  }

  /**
   * Returns whether the wait hooks resolved too; without them {@link #suspendActiveRoot} and {@link
   * #resumeActiveRoot} are no-ops.
   */
  public boolean isActiveRootWaitSupported() {
    return isSupported() && SUSPEND_ACTIVE_ROOT != null && RESUME_ACTIVE_ROOT != null;
  }

  /** Reports {@link #MISSING_HOOKS} unless every hook resolved; call only when CPA is enabled. */
  public void reportIfUnsupported() {
    if (!isSupported()) {
      report(MISSING_HOOKS);
    }
  }

  /** Returns whether the loaded ddprof stamps an edge with the tick it is given. */
  public boolean isEdgeTickSupported() {
    return isSupported() && RECORD_LOGICAL_EDGE_AT != null;
  }

  /** Returns whether the loaded ddprof can name the thread that completed an edge's input. */
  public boolean isEdgeCompleterSupported() {
    return isSupported() && RECORD_LOGICAL_EDGE_BY_COMPLETER != null;
  }

  /** Returns whether the loaded ddprof records the waits of a task inside a trace context. */
  public boolean isTracedTaskBlockSupported() {
    return isSupported() && RECORD_TRACED_TASK_BLOCK != null;
  }

  /**
   * Lets the profiler record a task's monitor and {@code Object.wait} waits once {@code admission}
   * accepts its id; see {@code JavaProfiler.setCpaWaitAdmission}. Returns whether ddprof does.
   */
  public boolean setCpaWaitAdmission(IntPredicate admission) {
    if (!isSupported() || SET_CPA_WAIT_ADMISSION == null) {
      return false;
    }
    try {
      return (boolean) SET_CPA_WAIT_ADMISSION.invokeExact(profiler, admission);
    } catch (Throwable t) {
      onFailure(t);
      return false;
    }
  }

  /**
   * Records a wait of the calling thread inside a trace context as a TaskBlock that names the
   * waiting and the unblocking task; see {@code JavaProfiler.recordTracedTaskBlock}.
   *
   * @return whether the interval was recorded
   */
  public boolean recordTracedTaskBlock(
      int state,
      long elapsedNanos,
      long blocker,
      long unblockingSpanId,
      int blockedTaskId,
      int unblockingTaskId) {
    if (!isTracedTaskBlockSupported()) {
      return false;
    }
    try {
      return (boolean)
          RECORD_TRACED_TASK_BLOCK.invokeExact(
              profiler,
              state,
              elapsedNanos,
              blocker,
              unblockingSpanId,
              blockedTaskId,
              unblockingTaskId);
    } catch (Throwable t) {
      onFailure(t);
      return false;
    }
  }

  /** Adds to the {@code cpa_unpark_states_refused} counter; a no-op without the hook. */
  public void addUnparkStatesRefused(long delta) {
    if (!isSupported() || ADD_UNPARK_STATES_REFUSED == null) {
      return;
    }
    try {
      ADD_UNPARK_STATES_REFUSED.invokeExact(profiler, delta);
    } catch (Throwable t) {
      onFailure(t);
    }
  }

  /** Sets the task id that samples of the calling thread carry. */
  public void setCurrentTaskId(int taskId) {
    if (!isSupported()) {
      return;
    }
    try {
      SET_CURRENT_TASK_ID.invokeExact(profiler, taskId);
    } catch (Throwable t) {
      onFailure(t);
    }
  }

  /**
   * Stops counting the calling thread in its root's {@code activeCount} until the matching {@link
   * #resumeActiveRoot}; call right before it may block on other threads of its request.
   */
  public void suspendActiveRoot() {
    if (!isActiveRootWaitSupported()) {
      return;
    }
    try {
      SUSPEND_ACTIVE_ROOT.invokeExact(profiler);
    } catch (Throwable t) {
      onFailure(t);
    }
  }

  /** Ends the wait of the matching {@link #suspendActiveRoot}; call on every exit of the wait. */
  public void resumeActiveRoot() {
    if (!isActiveRootWaitSupported()) {
      return;
    }
    try {
      RESUME_ACTIVE_ROOT.invokeExact(profiler);
    } catch (Throwable t) {
      onFailure(t);
    }
  }

  /**
   * Records one active segment of a logical task; {@code flags} bit 0 marks the root's lifetime
   * anchor instead, bit 1 that {@code readyTicks} is known, bit 3 a root segment credited by
   * fallback, dropped if the loaded ddprof lacks it, bit 4 an outstanding window of a summary task,
   * whose event is dropped if the loaded ddprof lacks it; bit 2 on an empty summary event marks
   * dropped windows (with bit 4) or runs: a ddprof without bit 2 rejects it, losing only the mark.
   */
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
    if (!isSupported()) {
      return;
    }
    if ((flags & FLAG_OUTSTANDING_WINDOW) != 0 && !OUTSTANDING_WINDOW_FLAG_SUPPORTED) {
      return; // without the flag the window would read as busy time
    }
    if (!ROOT_FALLBACK_FLAG_SUPPORTED) {
      flags &= ~FLAG_ROOT_FALLBACK;
    }
    try {
      RECORD_LOGICAL_TASK.invokeExact(
          profiler,
          localRootSpanId,
          spanId,
          taskId,
          taskType,
          poolId,
          readyTicks,
          startTicks,
          endTicks,
          flags);
    } catch (Throwable t) {
      onFailure(t);
    }
  }

  /** Whether the loaded ddprof accepts the root anchor's budget-exhausted flag. */
  public static boolean isBudgetFlagSupported() {
    return BUDGET_FLAG_SUPPORTED;
  }

  /**
   * Records the root task's anchor; {@code budgetExhausted} sets flags bit 2 only if {@link
   * #isBudgetFlagSupported()}, so an older ddprof still receives the anchor.
   */
  public void recordRootAnchor(
      long localRootSpanId,
      long spanId,
      String taskType,
      long startTicks,
      long endTicks,
      boolean budgetExhausted) {
    recordRootAnchor(localRootSpanId, spanId, taskType, startTicks, endTicks, budgetExhausted, 0L);
  }

  /**
   * Records the root task's anchor like {@link #recordRootAnchor(long, long, String, long, long,
   * boolean)}. An anchor that carries the budget-exhausted flag has the tick of the first refused
   * event, {@code truncatedAtTicks}, as its ready time (the anchor is otherwise ready at its
   * start): the trace is partial from then. A 0 or out-of-range tick is clamped into {@code
   * [startTicks, endTicks]}, and 0 reads as unknown, which leaves the start.
   */
  public void recordRootAnchor(
      long localRootSpanId,
      long spanId,
      String taskType,
      long startTicks,
      long endTicks,
      boolean budgetExhausted,
      long truncatedAtTicks) {
    int flags = FLAG_ANCHOR | FLAG_READY_KNOWN;
    long readyTicks = startTicks;
    if (budgetExhausted && BUDGET_FLAG_SUPPORTED) {
      flags |= FLAG_BUDGET_EXHAUSTED;
      if (truncatedAtTicks > 0) {
        readyTicks = Math.max(startTicks, Math.min(truncatedAtTicks, endTicks));
      }
    }
    recordLogicalTask(
        localRootSpanId,
        spanId,
        ROOT_TASK_ID,
        taskType,
        "",
        readyTicks,
        startTicks,
        endTicks,
        (byte) flags);
  }

  /** Records a dependency edge between two logical tasks. */
  public void recordLogicalEdge(long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
    if (!isSupported()) {
      return;
    }
    try {
      RECORD_LOGICAL_EDGE.invokeExact(profiler, localRootSpanId, fromTaskId, toTaskId, kind);
    } catch (Throwable t) {
      onFailure(t);
    }
  }

  /**
   * Records a dependency edge for an input that the calling thread completed, which the profiler
   * names as the edge's completer; a ddprof without {@link #isEdgeCompleterSupported()} records a
   * plain edge.
   */
  public void recordLogicalEdgeByCompleter(
      long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
    if (!isEdgeCompleterSupported()) {
      recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind);
      return;
    }
    try {
      RECORD_LOGICAL_EDGE_BY_COMPLETER.invokeExact(
          profiler, localRootSpanId, fromTaskId, toTaskId, kind);
    } catch (Throwable t) {
      onFailure(t);
    }
  }

  /**
   * Records a dependency edge stamped {@code ticks}, a {@code getCurrentTicks()} value; a ddprof
   * without {@link #isEdgeTickSupported()} stamps it now, and a tick of 0 or less is stamped now.
   */
  public void recordLogicalEdge(
      long localRootSpanId, int fromTaskId, int toTaskId, byte kind, long ticks) {
    if (!isEdgeTickSupported() || ticks <= 0) {
      recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind);
      return;
    }
    try {
      RECORD_LOGICAL_EDGE_AT.invokeExact(
          profiler, localRootSpanId, fromTaskId, toTaskId, kind, ticks);
    } catch (Throwable t) {
      onFailure(t);
    }
  }

  private void onFailure(Throwable t) {
    if (t instanceof LinkageError) {
      linkageFailed = true;
      report(MISSING_NATIVE);
    }
    // any other failure, VM errors included, loses one event: it must not reach application code
  }

  private void report(String reason) {
    if (REPORTED.compareAndSet(false, true)) {
      try {
        unsupportedReporter.accept(reason);
      } catch (RuntimeException ignored) {
        // reached from scope activation: a failing reporter must not reach application code
      }
    }
  }

  static boolean declaresField(Class<?> targetClass, String fieldName) {
    try {
      targetClass.getDeclaredField(fieldName);
      return true;
    } catch (NoSuchFieldException | SecurityException ignored) {
      return false;
    }
  }

  static MethodHandle findVirtual(
      Class<?> targetClass, String methodName, Class<?> returnType, Class<?>... parameterTypes) {
    try {
      return MethodHandles.lookup()
          .findVirtual(targetClass, methodName, MethodType.methodType(returnType, parameterTypes));
    } catch (NoSuchMethodException | IllegalAccessException ignored) {
      return null;
    }
  }
}
