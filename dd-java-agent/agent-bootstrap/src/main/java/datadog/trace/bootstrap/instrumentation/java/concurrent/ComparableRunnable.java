package datadog.trace.bootstrap.instrumentation.java.concurrent;

import datadog.context.ContextContinuation;
import datadog.trace.api.civisibility.coverage.TaskOwner;
import javax.annotation.Nullable;

public final class ComparableRunnable<T extends Runnable & Comparable<T>> extends Wrapper<T>
    implements Comparable<ComparableRunnable<T>> {

  public ComparableRunnable(T delegate, ContextContinuation continuation) {
    super(delegate, continuation);
  }

  ComparableRunnable(
      T delegate, ContextContinuation continuation, @Nullable TaskOwner coverageOwner) {
    super(delegate, continuation, coverageOwner);
  }

  @Override
  public int compareTo(ComparableRunnable<T> o) {
    return delegate.compareTo(o.delegate);
  }
}
