package datadog.trace.bootstrap.instrumentation.api;

/**
 * CPA hooks for hand-offs that bypass context continuations (futures, promises). Each acts on the
 * current context's sampled trace, else does nothing; task id 0 is an external or unsampled input.
 */
public interface LogicalTaskApi {
  /** Returns the id of the task that the calling thread runs, or 0. */
  default int currentTaskId() {
    return 0;
  }

  /**
   * Forks a child of the current task for {@code task} and records its FORK edge.
   *
   * @return the child's id, or 0 when nothing was recorded
   */
  default int onTaskFork(Object task) {
    return 0;
  }

  /** Records that {@code fromTaskId} completing allowed {@code toTaskId} to run. */
  default void onTaskComplete(int fromTaskId, int toTaskId) {}

  /**
   * Records a join of {@code inputTaskIds} feeding {@code toTaskId}.
   *
   * @param all {@code true} for an all-of join (JOIN_AND), {@code false} for any-of (JOIN_OR)
   */
  default void onJoinCreate(int[] inputTaskIds, int toTaskId, boolean all) {}

  LogicalTaskApi NOOP = new LogicalTaskApi() {};
}
