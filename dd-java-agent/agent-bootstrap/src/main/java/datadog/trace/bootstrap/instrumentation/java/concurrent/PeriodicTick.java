package datadog.trace.bootstrap.instrumentation.java.concurrent;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import javax.annotation.Nullable;

/**
 * A periodic task that a sampled CPA task scheduled: each run is a CPA task of its own, forked from
 * the scheduling task, instead of work with no task (the scheduler's threads carry no context) or
 * work the trace credits to its root. The scheduler's own context capture stays off for periodic
 * tasks, so the runs carry no span of their own: only the CPA task of each run attaches the span of
 * the scheduling context, for the length of the run.
 */
public final class PeriodicTick implements Runnable {
  private final Runnable delegate;
  // the context the task was scheduled in; dropped when its trace ended or records no more tasks
  @Nullable private volatile Context owner;

  private PeriodicTick(Runnable delegate, Context owner) {
    this.delegate = delegate;
    this.owner = owner;
  }

  /**
   * Returns {@code command} wrapped when the calling thread runs a sampled CPA task; unsampled
   * scheduling allocates nothing and returns {@code command}.
   */
  public static Runnable wrapIfSampled(@Nullable Runnable command) {
    if (command == null || command instanceof PeriodicTick || !LogicalTasks.mayRunSampledTask()) {
      return command;
    }
    Context context = Context.current();
    return LogicalTasks.traceOf(context) != null ? new PeriodicTick(command, context) : command;
  }

  @Override
  public void run() {
    Context context = owner;
    if (context != null) {
      ContextScope scope = LogicalTasks.forkTick(context, delegate);
      if (scope != null) {
        try {
          delegate.run();
        } finally {
          scope.close();
        }
        return;
      }
      owner = null;
    }
    delegate.run();
  }
}
