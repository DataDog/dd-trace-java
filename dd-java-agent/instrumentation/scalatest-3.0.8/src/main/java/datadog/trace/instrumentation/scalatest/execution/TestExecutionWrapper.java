package datadog.trace.instrumentation.scalatest.execution;

import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import java.util.concurrent.TimeUnit;
import org.scalatest.Canceled;
import org.scalatest.Outcome;
import org.scalatest.SuperEngine;
import scala.Function1;

public class TestExecutionWrapper implements scala.Function1<SuperEngine<?>.TestLeaf, Outcome> {
  private final scala.Function1<SuperEngine<?>.TestLeaf, Outcome> delegate;
  private final TestExecutionPolicy executionPolicy;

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
      if (executionPolicy.suppressFailures(durationMillis)) {
        Throwable t = outcome.toOption().get();
        return Canceled.apply(
            new SuppressedTestFailedException("Test failed and will be retried", t, 0));
      }
    }

    return outcome;
  }

  public boolean applicable() {
    return executionPolicy.applicable();
  }
}
