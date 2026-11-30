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

  /** Returns the profiler tick count that timestamps every CPA event. */
  long currentTicks();

  /** Sets the logical task id that samples taken on the calling thread carry; 0 clears it. */
  void setCurrentTaskId(int taskId);

  /** Records one active segment of a logical task, attributed to the calling thread. */
  void recordLogicalTask(
      long localRootSpanId,
      long spanId,
      int taskId,
      String taskType,
      String poolId,
      long readyTicks,
      long startTicks,
      long endTicks);

  /** Records a dependency edge between two tasks of the same local trace, timestamped now. */
  void recordLogicalEdge(long localRootSpanId, int fromTaskId, int toTaskId, byte kind);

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
            long endTicks) {}

        @Override
        public void recordLogicalEdge(
            long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {}
      };
}
