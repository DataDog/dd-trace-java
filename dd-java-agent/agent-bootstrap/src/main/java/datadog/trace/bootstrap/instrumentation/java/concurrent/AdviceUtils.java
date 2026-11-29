package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.isAsyncPropagationEnabled;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.api.Tracer;
import datadog.trace.api.civisibility.coverage.TaskOwner;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import javax.annotation.Nullable;

/** Helper utils for Runnable/Callable instrumentation */
public class AdviceUtils {

  /**
   * Start scope for a given task
   *
   * @param contextStore context storage for task's state
   * @param task task to start scope for
   * @param <T> task's type
   * @return scope if scope was started, or null
   */
  public static <T> ContextScope startTaskScope(
      final ContextStore<T, State> contextStore, final T task) {
    return startTaskScope(contextStore.get(task));
  }

  /**
   * Starts the scope of a task: activates the context its submission captured and, while line
   * coverage is on, runs it for the coverage owner its submission took.
   *
   * @return the scope to close when the task ends, or null if there is nothing to end
   */
  @Nullable
  public static ContextScope startTaskScope(State state) {
    if (state != null) {
      ContextScope scope = null;
      final ContextContinuation continuation = state.getAndResetContinuation();
      if (continuation != null) {
        scope = continuation.resume();
        // important - stop timing after the scope has been activated so the time in the queue can
        // be attributed to the correct context without duplicating the propagated information
        state.stopTiming();
      }
      if (TaskOwner.isEnabled()) {
        return CoverageTaskScope.start(scope, state.takeCoverageOwner());
      }
      return scope;
    }
    return null;
  }

  public static void endTaskScope(final ContextScope scope) {
    if (null != scope) {
      scope.close();
    }
  }

  public static <T> void cancelTask(ContextStore<T, State> contextStore, final T task) {
    State state = contextStore.get(task);
    if (null != state) {
      state.closeContinuation();
      if (TaskOwner.isEnabled()) {
        state.takeCoverageOwner();
      }
    }
  }

  /**
   * Determines whether the given context should be captured for async propagation. The root context
   * is never captured; similarly a context with an invalid span is deliberately excluded from async
   * propagation to support {@link Tracer#muteTracing()}
   *
   * @param context the context to check
   * @return {@code true} if the context should be captured; otherwise {@code false}
   */
  public static boolean shouldCapture(Context context) {
    if (context == Context.root()) {
      return false;
    }
    AgentSpan span = AgentSpan.fromContext(context);
    // propagate contexts with no span or a valid span, when flag is on
    return (span == null || span.isValid()) && isAsyncPropagationEnabled();
  }

  /**
   * Captures what a task's submission hands over: the current context, if it should be propagated,
   * and, while line coverage is on, the coverage owner of the submitting code. A later submission
   * of the same task replaces the owner.
   */
  public static <T> void capture(ContextStore<T, State> contextStore, T task) {
    Context context = Context.current();
    boolean propagate = shouldCapture(context);
    boolean takeOwner = TaskOwner.isEnabled();
    if (propagate || takeOwner) {
      State state = contextStore.get(task);
      if (null == state) {
        state = State.FACTORY.create();
        contextStore.put(task, state);
      }
      if (propagate) {
        state.captureAndSetContinuation(context);
      }
      if (takeOwner) {
        state.captureCoverageOwner();
      }
    }
  }
}
