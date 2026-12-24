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
  private Failure lastSuppressedFailure;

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
    if (lastSuppressedFailure == null) {
      super.fireTestFinished(description);
      return;
    }

    List<RunListener> listeners = JUnit4Utils.runListenersFromRunNotifier(this);
    for (RunListener listener : listeners) {
      TracingListener tracingListener = JUnit4Utils.toTracingListener(listener);
      if (tracingListener != null) {
        try {
          tracingListener.testFinished(description);
        } catch (Exception ignored) {
        }
      }
    }

    boolean propagate = executionPolicy.shouldPropagateFailure();
    Failure suppressedFailure = lastSuppressedFailure;
    if (propagate || !executionPolicy.hasSuppressedFailure()) {
      lastSuppressedFailure = null;
    }

    for (RunListener listener : listeners) {
      if (JUnit4Utils.toTracingListener(listener) == null) {
        try {
          if (propagate) {
            listener.testFailure(suppressedFailure);
          }
          listener.testFinished(description);
        } catch (Exception ignored) {
        }
      }
    }
  }

  @Override
  public void fireTestIgnored(Description description) {
    if (lastSuppressedFailure == null) {
      super.fireTestIgnored(description);
      return;
    }

    List<RunListener> listeners = JUnit4Utils.runListenersFromRunNotifier(this);
    for (RunListener listener : listeners) {
      TracingListener tracingListener = JUnit4Utils.toTracingListener(listener);
      if (tracingListener != null) {
        try {
          tracingListener.testIgnored(description);
        } catch (Exception ignored) {
        }
      }
    }

    boolean propagate = executionPolicy.shouldPropagateFailure();
    Failure suppressedFailure = lastSuppressedFailure;
    if (propagate || !executionPolicy.hasSuppressedFailure()) {
      lastSuppressedFailure = null;
    }

    for (RunListener listener : listeners) {
      if (JUnit4Utils.toTracingListener(listener) == null) {
        try {
          if (propagate) {
            listener.testStarted(description);
            listener.testFailure(suppressedFailure);
            listener.testFinished(description);
          } else {
            listener.testIgnored(description);
          }
        } catch (Exception ignored) {
        }
      }
    }
  }

  @Override
  public void fireTestFailure(Failure failure) {
    long durationMillis =
        testStartNanos != 0L
            ? TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - testStartNanos)
            : 0L;
    if (!executionPolicy.suppressCurrentFailure(durationMillis)) {
      lastSuppressedFailure = null;
      super.fireTestFailure(failure);
      return;
    }

    lastSuppressedFailure = failure;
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
