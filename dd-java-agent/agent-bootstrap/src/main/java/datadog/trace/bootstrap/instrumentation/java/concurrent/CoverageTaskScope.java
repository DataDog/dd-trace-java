package datadog.trace.bootstrap.instrumentation.java.concurrent;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import datadog.trace.api.civisibility.coverage.TaskOwner;
import javax.annotation.Nullable;

/**
 * The scope of a task that runs for the coverage owner its submission took. Closing it closes the
 * scope of the task's context, if there is one, and gives the thread back the owner it had before.
 */
final class CoverageTaskScope implements ContextScope {

  @Nullable private final ContextScope scope;
  @Nullable private final TaskOwner previous;

  private CoverageTaskScope(@Nullable ContextScope scope, @Nullable TaskOwner previous) {
    this.scope = scope;
    this.previous = previous;
  }

  /**
   * Starts running the task for its owner.
   *
   * @param scope the scope of the task's context, or null if none was activated
   * @param owner the owner the task's submission took, or null if it took none
   * @return the given scope when there is no owner, else a scope that also ends the owner's run
   */
  @Nullable
  static ContextScope start(@Nullable ContextScope scope, @Nullable TaskOwner owner) {
    if (owner == null) {
      return scope;
    }
    return new CoverageTaskScope(scope, ProbeRecorder.startTask(owner));
  }

  @Override
  public Context context() {
    return scope != null ? scope.context() : Context.root();
  }

  @Override
  public void close() {
    try {
      if (scope != null) {
        scope.close();
      }
    } finally {
      ProbeRecorder.endTask(previous);
    }
  }
}
