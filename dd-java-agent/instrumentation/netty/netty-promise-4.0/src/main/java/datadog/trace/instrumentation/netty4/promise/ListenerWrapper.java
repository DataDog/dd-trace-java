package datadog.trace.instrumentation.netty4.promise;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.SkipCompletableFutureContextCapture;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GenericFutureListener;
import io.netty.util.concurrent.GenericProgressiveFutureListener;
import io.netty.util.concurrent.ProgressiveFuture;

public final class ListenerWrapper {

  /**
   * Wraps {@code listener} to run in the context active now. With CPA on, the listener is a task of
   * its own: one added to a promise that is not done yet awaits it, so its readiness is unknown
   * until the completer's task links to it ({@link GenericWrapper#operationComplete}).
   */
  public static GenericFutureListener wrapIfNeeded(
      final GenericFutureListener listener, final Future<?> promise) {
    if (listener == null
        || listener instanceof GenericWrapper
        || listener instanceof SkipCompletableFutureContextCapture) {
      return listener;
    }
    ContextContinuation continuation = Context.current().capture();
    if (continuation.context() == Context.root()) {
      return listener;
    }
    boolean awaitsCompletion = false;
    if (LogicalTasks.CONFIGURED) {
      LogicalTasks.describe(continuation, listener);
      awaitsCompletion = !promise.isDone();
      if (awaitsCompletion) {
        LogicalTasks.deferReady(continuation);
      }
    }
    if (listener instanceof GenericProgressiveFutureListener) {
      return new GenericProgressiveWrapper(
          (GenericProgressiveFutureListener<?>) listener, continuation, awaitsCompletion);
    }
    return new GenericWrapper(listener, continuation, awaitsCompletion);
  }

  private static class GenericWrapper<T extends Future<?>> implements GenericFutureListener<T> {

    private final GenericFutureListener<T> listener;
    final ContextContinuation continuation;
    // the promise was not done when the listener was added: the completer's task is its input
    private final boolean awaitsCompletion;

    public GenericWrapper(
        final GenericFutureListener<T> listener,
        ContextContinuation continuation,
        boolean awaitsCompletion) {
      this.listener = listener;
      this.continuation = continuation;
      this.awaitsCompletion = awaitsCompletion;
    }

    @Override
    public void operationComplete(T future) throws Exception {
      if (awaitsCompletion) {
        // runs on the thread that notifies the listeners, in the task that completed the promise
        // or the event-loop task it forked; a completer outside the trace links from 0
        LogicalTask listenerTask = LogicalTasks.logicalTaskOf(continuation);
        if (listenerTask != null) {
          LogicalTasks.completeFromCompleter(listenerTask);
        }
      }
      try (ContextScope scope = continuation.resume()) {
        listener.operationComplete(future);
      }
    }
  }

  private static class GenericProgressiveWrapper<S extends ProgressiveFuture<?>>
      extends GenericWrapper<S> implements GenericProgressiveFutureListener<S> {

    private final GenericProgressiveFutureListener<S> listener;

    public GenericProgressiveWrapper(
        GenericProgressiveFutureListener<S> listener,
        ContextContinuation continuation,
        boolean awaitsCompletion) {
      super(listener, continuation, awaitsCompletion);
      this.listener = listener;
    }

    @Override
    public void operationProgressed(S future, long progress, long total) throws Exception {
      // not yet complete, not ready to do final activation of continuation
      try (ContextScope scope = continuation.context().attach()) {
        listener.operationProgressed(future, progress, total);
      }
    }
  }
}
