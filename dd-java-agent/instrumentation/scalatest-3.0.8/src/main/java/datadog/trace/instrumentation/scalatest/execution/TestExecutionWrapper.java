package datadog.trace.instrumentation.scalatest.execution;

import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import java.util.concurrent.TimeUnit;
import org.scalatest.Canceled;
import org.scalatest.Failed;
import org.scalatest.Outcome;
import org.scalatest.SuperEngine;
import scala.Function1;

public class TestExecutionWrapper implements scala.Function1<SuperEngine<?>.TestLeaf, Outcome> {
  private final scala.Function1<SuperEngine<?>.TestLeaf, Outcome> delegate;
  private final TestExecutionPolicy executionPolicy;
  private Throwable lastSuppressedFailure;

  public TestExecutionWrapper(
      Function1<SuperEngine<?>.TestLeaf, Outcome> delegate, TestExecutionPolicy executionPolicy) {
    this.delegate = delegate;
    this.executionPolicy = executionPolicy;
  }

  @Override
  public Outcome apply(SuperEngine<?>.TestLeaf testLeaf) {
    long startNanos = System.nanoTime();
    Outcome outcome = delegate.apply(testLeaf);

    if (outcome.isFailed()) {
      long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      if (executionPolicy.suppressCurrentFailure(durationMillis)) {
        Throwable t = outcome.toOption().get();
        lastSuppressedFailure = t;
        return Canceled.apply(
            new SuppressedTestFailedException("Test failed and will be retried", t, 0));
      }
      lastSuppressedFailure = null;
    } else if (outcome.isSucceeded()) {
      lastSuppressedFailure = null;
    } else if ((outcome.isCanceled() || outcome.isPending())
        && lastSuppressedFailure != null
        && executionPolicy.hasSuppressedFailure()) {
      String skipReason =
          outcome.isPending()
              ? "pending"
              : (outcome.toOption().isDefined() ? outcome.toOption().get().getMessage() : null);
      Throwable failure = lastSuppressedFailure;
      lastSuppressedFailure = null;
      return Failed.apply(new PropagatedTestFailedException(skipReason, failure));
    }

    return outcome;
  }

  public boolean applicable() {
    return executionPolicy.applicable();
  }
}
