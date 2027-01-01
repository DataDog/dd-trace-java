package datadog.trace.instrumentation.junit4.execution;

import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.instrumentation.junit4.JUnit4Utils;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.runner.Description;
import org.junit.runner.notification.Failure;
import org.junit.runner.notification.RunListener;
import org.junit.runner.notification.RunNotifier;
import org.junit.runner.notification.StoppedByUserException;

public class FailureSuppressingNotifier extends RunNotifier {

  @FunctionalInterface
  private interface ListenerCallback {
    void notify(RunListener listener) throws Exception;
  }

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
    notifyListeners(listeners, true, listener -> listener.testFinished(description));

    Failure failureToPropagate = consumeFailureToPropagate();
    if (failureToPropagate != null) {
      notifyListeners(listeners, false, listener -> listener.testFailure(failureToPropagate));
    }
    notifyListeners(listeners, false, listener -> listener.testFinished(description));
  }

  @Override
  public void fireTestIgnored(Description description) {
    if (lastSuppressedFailure == null) {
      super.fireTestIgnored(description);
      return;
    }

    List<RunListener> listeners = JUnit4Utils.runListenersFromRunNotifier(this);
    notifyListeners(listeners, true, listener -> listener.testIgnored(description));

    Failure failureToPropagate = consumeFailureToPropagate();
    if (failureToPropagate != null) {
      notifyListeners(listeners, false, listener -> listener.testStarted(description));
      notifyListeners(listeners, false, listener -> listener.testFailure(failureToPropagate));
      notifyListeners(listeners, false, listener -> listener.testFinished(description));
    } else {
      notifyListeners(listeners, false, listener -> listener.testIgnored(description));
    }
  }

  private Failure consumeFailureToPropagate() {
    boolean propagate = executionPolicy.shouldPropagateFailure();
    Failure suppressedFailure = lastSuppressedFailure;
    if (propagate || !executionPolicy.hasSuppressedFailure()) {
      lastSuppressedFailure = null;
    }
    return propagate ? suppressedFailure : null;
  }

  @Override
  public void fireTestFailure(Failure failure) {
    if (Description.TEST_MECHANISM.equals(failure.getDescription())) {
      super.fireTestFailure(failure);
      return;
    }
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
    notifyListeners(listeners, true, listener -> listener.testFailure(failure));
    // Converting failure into assumption failure,
    // so that the build does not fail.
    notifyListeners(listeners, false, listener -> listener.testAssumptionFailure(failure));
  }

  private void notifyListeners(
      List<RunListener> listeners, boolean tracingOnly, ListenerCallback callback) {
    List<RunListener> safeListeners = new ArrayList<>(listeners.size());
    List<Failure> failures = new ArrayList<>();
    for (RunListener listener : listeners) {
      boolean isTracing = JUnit4Utils.toTracingListener(listener) != null;
      if (isTracing == tracingOnly) {
        try {
          callback.notify(listener);
          safeListeners.add(listener);
        } catch (Exception e) {
          failures.add(new Failure(Description.TEST_MECHANISM, e));
        }
      } else {
        safeListeners.add(listener);
      }
    }
    notifyListenerFailures(safeListeners, failures);
  }

  private void notifyListenerFailures(List<RunListener> safeListeners, List<Failure> failures) {
    if (failures.isEmpty() || safeListeners.isEmpty()) {
      return;
    }
    List<RunListener> nextSafeListeners = new ArrayList<>(safeListeners.size());
    List<Failure> nextFailures = new ArrayList<>();
    for (RunListener listener : safeListeners) {
      try {
        for (Failure failure : failures) {
          listener.testFailure(failure);
        }
        nextSafeListeners.add(listener);
      } catch (Exception e) {
        nextFailures.add(new Failure(Description.TEST_MECHANISM, e));
      }
    }
    if (!nextFailures.isEmpty() && !nextSafeListeners.isEmpty()) {
      notifyListenerFailures(nextSafeListeners, nextFailures);
    }
  }
}
