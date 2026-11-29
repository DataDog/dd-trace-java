package datadog.trace.bootstrap.instrumentation.java.concurrent;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;

/** A continuation that resumes into a scope that a test made. */
final class FakeContinuation implements ContextContinuation {
  private final ContextScope scope;

  FakeContinuation(ContextScope scope) {
    this.scope = scope;
  }

  @Override
  public ContextContinuation hold() {
    return this;
  }

  @Override
  public Context context() {
    return scope.context();
  }

  @Override
  public ContextScope resume() {
    return scope;
  }

  @Override
  public void release() {}

  /** A scope that records whether it was closed, and can fail when it closes. */
  static final class FakeScope implements ContextScope {
    private final RuntimeException closeFailure;
    boolean closed;

    /**
     * @param closeFailure what closing the scope throws, or null if it closes normally
     */
    FakeScope(RuntimeException closeFailure) {
      this.closeFailure = closeFailure;
    }

    @Override
    public Context context() {
      return Context.root();
    }

    @Override
    public void close() {
      closed = true;
      if (closeFailure != null) {
        throw closeFailure;
      }
    }
  }
}
