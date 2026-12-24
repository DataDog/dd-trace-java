package datadog.trace.instrumentation.junit4.execution;

import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.instrumentation.junit4.JUnit4Utils;
import datadog.trace.instrumentation.junit4.TracingListener;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.runner.Description;
import org.junit.runner.notification.Failure;
import org.junit.runner.notification.RunListener;
import org.junit.runner.notification.RunNotifier;
import org.junit.runner.notification.StoppedByUserException;

public class FailureSuppressingNotifier extends RunNotifier {

  private final TestExecutionPolicy executionPolicy;
  private long testStartNanos;

  public FailureSuppressingNotifier(TestExecutionPolicy executionPolicy, RunNotifier notifier) {
    this.executionPolicy = executionPolicy;

    List<RunListener> listeners = JUnit4Utils.runListenersFromRunNotifier(notifier);
    for (RunListener listener : listeners) {
      addListener(listener);
    }
  }

  @Override
  public void fireTestStarted(Description description) throws StoppedByUserException {
    testStartNanos = System.nanoTime();
    super.fireTestStarted(description);
  }

  @Override
  public void fireTestFinished(Description description) {
    testStartNanos = 0L;
    super.fireTestFinished(description);
  }

  @Override
  public void fireTestFailure(Failure failure) {
    long durationMillis =
        testStartNanos != 0L
            ? TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - testStartNanos)
            : 0L;
    if (!executionPolicy.suppressFailures(durationMillis)) {
      super.fireTestFailure(failure);
      return;
    }

    List<RunListener> listeners = JUnit4Utils.runListenersFromRunNotifier(this);
    for (RunListener listener : listeners) {
      TracingListener tracingListener = JUnit4Utils.toTracingListener(listener);
      if (tracingListener != null) {
        tracingListener.testFailure(failure);
      } else {
        // Converting failure into assumption failure,
        // so that the build does not fail.
        listener.testAssumptionFailure(failure);
      }
    }
  }
}
