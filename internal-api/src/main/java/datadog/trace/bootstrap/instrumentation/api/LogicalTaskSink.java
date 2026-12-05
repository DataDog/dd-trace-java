package datadog.trace.bootstrap.instrumentation.api;

/**
 * Receives CPA events; ddprof writes them as {@code datadog.LogicalTask} / {@code
 * datadog.LogicalEdge} JFR events and stamps samples with the per-thread task id.
 */
public interface LogicalTaskSink {
  /** {@code LogicalEdge.kind}: the source task forked the target task. */
  byte FORK = 1;

  /** {@code LogicalEdge.kind}: the source task completed the single input of the target task. */
  byte COMPLETE = 2;

  /** {@code LogicalEdge.kind}: the source task completed one input of an all-of join. */
  byte JOIN_AND = 3;

  /** {@code LogicalEdge.kind}: the source task completed one input of an any-of join. */
  byte JOIN_OR = 4;

  /** {@code LogicalTask.flags}: the root's lifetime anchor, spanning its whole local root span. */
  byte ANCHOR = 1;

  /** {@code LogicalTask.flags}: {@code readyTicks} is the task's ready time; unset, it is 0. */
  byte READY_KNOWN = 2;

  /**
   * {@code LogicalTask.flags}, on the root's {@link #ANCHOR}: the trace ran out of event budget, so
   * it dropped events or ran tasks inline without recording them. On an empty event of a remote
   * summary: it dropped windows ({@link #OUTSTANDING_WINDOW} set) or busy runs from that tick on.
   */
  byte BUDGET_EXHAUSTED = 4;

  /**
   * {@code LogicalTask.flags}, on a segment of the root task: it ran in a context naming no task of
   * the trace, on a thread other than the one that started the root span, so it was credited to the
   * root by fallback.
   */
  byte ROOT_FALLBACK = 8;

  /**
   * {@code LogicalTask.flags}, on a segment of a remote summary task ({@code
   * summary:<n>:remote:*}): not busy time but a window {@code [startTicks, endTicks]} in which a
   * member's remote call was outstanding. A ddprof that does not declare this bit cannot carry it.
   */
  byte OUTSTANDING_WINDOW = 16;

  /** Returns the profiler tick count that timestamps every CPA event. */
  long currentTicks();

  /** Sets the logical task id that samples taken on the calling thread carry; 0 clears it. */
  void setCurrentTaskId(int taskId);

  /**
   * Stops counting the calling thread in the {@code activeCount} of its local root span until the
   * matching {@link #resumeActiveRoot}: it is about to block on other threads of its request. Calls
   * nest; the default does nothing.
   */
  default void suspendActiveRoot() {}

  /**
   * Ends the wait of the matching {@link #suspendActiveRoot}; call it on every exit of the wait.
   */
  default void resumeActiveRoot() {}

  /**
   * Records one active segment of a logical task, attributed to the calling thread, or the root
   * task's {@link #ANCHOR}.
   *
   * @param flags {@link #ANCHOR}, {@link #READY_KNOWN}, {@link #ROOT_FALLBACK} and {@link
   *     #OUTSTANDING_WINDOW} bits, and {@link #BUDGET_EXHAUSTED} on a mark of dropped events
   */
  void recordLogicalTask(
      long localRootSpanId,
      long spanId,
      int taskId,
      String taskType,
      String poolId,
      long readyTicks,
      long startTicks,
      long endTicks,
      byte flags);

  /**
   * Records the root task's {@link #ANCHOR} over {@code [startTicks, endTicks]}; {@code
   * budgetExhausted} asks for {@link #BUDGET_EXHAUSTED}. The default records the anchor without
   * that flag, for a sink whose event format lacks it.
   */
  default void recordRootAnchor(
      long localRootSpanId,
      long spanId,
      String taskType,
      long startTicks,
      long endTicks,
      boolean budgetExhausted) {
    recordLogicalTask(
        localRootSpanId,
        spanId,
        LogicalTraceState.ROOT_TASK_ID,
        taskType,
        "",
        startTicks,
        startTicks,
        endTicks,
        (byte) (ANCHOR | READY_KNOWN));
  }

  /**
   * Records the root task's {@link #ANCHOR} like {@link #recordRootAnchor(long, long, String, long,
   * long, boolean)}, and when {@code budgetExhausted} also tells from when the trace is partial:
   * {@code truncatedAtTicks} is the tick at which the budget first refused an event or task, 0 if
   * unknown. A sink that can carry it writes it as the anchor's ready time; the default drops it.
   */
  default void recordRootAnchor(
      long localRootSpanId,
      long spanId,
      String taskType,
      long startTicks,
      long endTicks,
      boolean budgetExhausted,
      long truncatedAtTicks) {
    recordRootAnchor(localRootSpanId, spanId, taskType, startTicks, endTicks, budgetExhausted);
  }

  /** Records a dependency edge between two tasks of the same local trace, timestamped now. */
  void recordLogicalEdge(long localRootSpanId, int fromTaskId, int toTaskId, byte kind);

  /**
   * Records an edge, timestamped now, for an input that the calling thread has just completed: a
   * sink that can name the thread records it as the edge's completer. The default records a plain
   * edge.
   */
  default void recordLogicalEdgeByCompleter(
      long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
    recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind);
  }

  /**
   * Records an edge timestamped {@code ticks}, a {@link #currentTicks()} value, for an edge sent
   * after the moment it happened. A sink that does not {@link #supportsEdgeTicks} stamps it now.
   */
  default void recordLogicalEdge(
      long localRootSpanId, int fromTaskId, int toTaskId, byte kind, long ticks) {
    recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind);
  }

  /**
   * Whether {@link #recordLogicalEdge(long, int, int, byte, long)} keeps the tick it is given. The
   * tracer sends an edge late only to a sink that does, since a late stamp would shift the edge.
   */
  default boolean supportsEdgeTicks() {
    return false;
  }

  LogicalTaskSink NOOP =
      new LogicalTaskSink() {
        @Override
        public long currentTicks() {
          return 0;
        }

        @Override
        public void setCurrentTaskId(int taskId) {}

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
            byte flags) {}

        @Override
        public void recordLogicalEdge(
            long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {}
      };
}
