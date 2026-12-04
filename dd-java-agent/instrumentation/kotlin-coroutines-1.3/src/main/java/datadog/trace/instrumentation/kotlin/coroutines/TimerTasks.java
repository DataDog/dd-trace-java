package datadog.trace.instrumentation.kotlin.coroutines;

import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;

/**
 * CPA only: marks a thread while the event loop of a coroutine dispatcher runs one of its timer
 * tasks (a {@code delay} that expires, a {@code withTimeout} that fires). A coroutine that the
 * timer resumes is not resumed by the task the thread runs: the loop fires the timer between the
 * coroutines it runs, with the context of whoever called the loop (for {@code runBlocking}, the
 * caller that is parked in it).
 */
public final class TimerTasks {
  // per thread, the timer tasks in progress; touched only on a thread that may run a sampled task
  private static final ThreadLocal<int[]> RUNNING = new ThreadLocal<>();

  private TimerTasks() {}

  /**
   * Marks the calling thread as running a timer task.
   *
   * @return whether it was marked, to pass to {@link #exit}; {@code false} on a thread that runs no
   *     sampled task: its resumes emit no edge anyway, and it gets no thread-local entry
   */
  public static boolean enter() {
    if (!LogicalTasks.mayRunSampledTask()) {
      return false;
    }
    int[] depth = RUNNING.get();
    if (depth == null) {
      depth = new int[1];
      RUNNING.set(depth);
    }
    depth[0]++;
    return true;
  }

  /** Undoes an {@link #enter} that returned {@code true}. */
  public static void exit() {
    int[] depth = RUNNING.get();
    if (depth != null) {
      depth[0]--;
    }
  }

  /** Whether the calling thread may run a sampled task and is inside a timer task. */
  public static boolean resumedByTimer() {
    if (!LogicalTasks.mayRunSampledTask()) {
      return false;
    }
    int[] depth = RUNNING.get();
    return depth != null && depth[0] > 0;
  }
}
