package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static datadog.trace.bootstrap.instrumentation.java.concurrent.ExcludeFilter.ExcludeType.RUNNABLE;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.ExcludeFilter.exclude;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import datadog.trace.api.civisibility.coverage.TaskOwner;
import java.util.concurrent.RunnableFuture;
import javax.annotation.Nullable;

public class Wrapper<T extends Runnable> implements Runnable, AutoCloseable {

  @SuppressWarnings({"unchecked", "rawtypes"})
  public static <T extends Runnable> Runnable wrap(T task) {
    if (task instanceof Wrapper
        || task instanceof RunnableFuture
        || task == null
        || exclude(RUNNABLE, task)) {
      return task;
    }
    ContextContinuation continuation = Context.current().capture();
    boolean propagate = continuation.context() != Context.root();
    TaskOwner owner = TaskOwner.isEnabled() ? ProbeRecorder.taskOwner() : null;
    if (propagate || owner != null) {
      ContextContinuation carried = propagate ? continuation : null;
      if (task instanceof Comparable) {
        return new ComparableRunnable(task, carried, owner);
      }
      return new Wrapper<>(task, carried, owner);
    }
    // don't wrap unless there is scope to propagate or a coverage owner to carry
    return task;
  }

  public static Runnable unwrap(Runnable task) {
    return task instanceof Wrapper ? ((Wrapper<?>) task).unwrap() : task;
  }

  protected final T delegate;
  private final ContextContinuation continuation;

  /** The coverage owner the submission took, or null when line coverage is off. */
  @Nullable private final TaskOwner coverageOwner;

  public Wrapper(T delegate, ContextContinuation continuation) {
    this(delegate, continuation, null);
  }

  Wrapper(T delegate, ContextContinuation continuation, @Nullable TaskOwner coverageOwner) {
    this.delegate = delegate;
    this.continuation = continuation;
    this.coverageOwner = coverageOwner;
  }

  @Override
  public void run() {
    try (ContextScope scope = activate()) {
      delegate.run();
    }
  }

  public void cancel() {
    if (null != continuation) {
      continuation.release();
    }
  }

  public T unwrap() {
    return delegate;
  }

  private ContextScope activate() {
    ContextScope scope = null == continuation ? null : continuation.resume();
    return CoverageTaskScope.start(scope, coverageOwner);
  }

  @Override
  public void close() throws Exception {
    cancel();
    if (delegate instanceof AutoCloseable) {
      ((AutoCloseable) delegate).close();
    }
  }
}
