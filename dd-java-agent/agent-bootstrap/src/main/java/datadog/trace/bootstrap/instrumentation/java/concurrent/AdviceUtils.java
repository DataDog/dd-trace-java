package datadog.trace.bootstrap.instrumentation.java.concurrent;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.api.Tracer;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import java.util.concurrent.Future;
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

  @Nullable
  public static ContextScope startTaskScope(State state) {
    if (state != null) {
      final ContextContinuation continuation = state.getAndResetContinuation();
      if (continuation != null) {
        final ContextScope scope = continuation.resume();
        // important - stop timing after the scope has been activated so the time in the queue can
        // be attributed to the correct context without duplicating the propagated information
        state.stopTiming();
        return scope;
      }
    }
    return null;
  }

  public static void endTaskScope(final ContextScope scope) {
    if (null != scope) {
      scope.close();
    }
  }

  /**
   * Ends the CPA wait of {@code waiting} on {@code future}: a COMPLETE edge from the task that ran
   * it into the waiting task, stamped at wake, then its segment reopens. No edge for a future of
   * another trace, or one cancelled or not done (timeout, interrupt).
   */
  public static <T extends Future<?>> void endWait(
      ContextStore<T, State> contextStore, final T future, final LogicalTask waiting) {
    try {
      State state = future.isDone() && !future.isCancelled() ? contextStore.get(future) : null;
      LogicalTask producer = state != null ? state.logicalTask() : null;
      if (producer != null && producer.trace() == waiting.trace()) {
        int from = producer.id();
        if (from != 0 && from != waiting.id()) {
          waiting.trace().emitEdge(from, waiting.id(), LogicalTaskSink.COMPLETE);
        }
      }
    } finally {
      LogicalTasks.endWait(waiting);
    }
  }

  public static <T> void cancelTask(ContextStore<T, State> contextStore, final T task) {
    State state = contextStore.get(task);
    if (null != state) {
      state.closeContinuation();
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
    return (span == null || span.isValid()) && Context.isCaptureEnabled();
  }

  public static <T> void capture(ContextStore<T, State> contextStore, T task) {
    capture(contextStore, task, task);
  }

  /**
   * Captures like {@link #capture(ContextStore, Object)}, naming the CPA task after {@code
   * logicalTask} (e.g. the user callback that an internal wrapper task runs).
   */
  public static <T> void capture(ContextStore<T, State> contextStore, T task, Object logicalTask) {
    capture(contextStore, task, logicalTask, null);
  }

  /**
   * Captures like {@link #capture(ContextStore, Object, Object)} for a task that wraps other work:
   * its CPA task adopts {@code inner}, the task already forked for that work, when there is one.
   */
  public static <T> void capture(
      ContextStore<T, State> contextStore,
      T task,
      Object logicalTask,
      @Nullable LogicalTask inner) {
    Context context = Context.current();
    if (shouldCapture(context)) {
      State state = contextStore.get(task);
      if (null == state) {
        state = State.FACTORY.create();
        contextStore.put(task, state);
      }
      // the task this runnable ran last, read before a new capture replaces it
      LogicalTask previous = LogicalTasks.REUSE_RESUBMITTED ? state.logicalTask() : null;
      if (state.captureAndSetContinuation(context) && LogicalTasks.CONFIGURED) {
        state.adoptOrDescribeLogicalTask(inner, previous, logicalTask);
      }
    }
  }

  /** Returns the CPA task recorded in {@code state}, or {@code null}. */
  @Nullable
  public static LogicalTask logicalTaskOf(@Nullable State state) {
    return state != null ? state.logicalTask() : null;
  }
}
