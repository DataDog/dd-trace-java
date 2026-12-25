package datadog.trace.instrumentation.karate2;

import datadog.trace.api.civisibility.execution.ExecutionAggregation;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.api.civisibility.execution.TestStatus;
import datadog.trace.api.civisibility.telemetry.tag.RetryReason;

/**
 * Wraps an in-progress {@link TestExecutionTracker} when Karate aborts the suite and cannot run
 * further retries, recording the current execution as final with its actual failure suppression
 * outcome while preserving accumulated retry metadata and counters.
 */
public final class FinalizingExecutionTracker implements TestExecutionTracker {

  private final TestExecutionTracker delegate;
  private final boolean suppressFailures;

  private FinalizingExecutionTracker(TestExecutionTracker delegate, boolean suppressFailures) {
    this.delegate = delegate;
    this.suppressFailures = suppressFailures;
  }

  public static TestExecutionTracker wrap(TestExecutionTracker delegate, boolean suppressFailures) {
    return new FinalizingExecutionTracker(delegate, suppressFailures);
  }

  @Override
  public void onExecutionStart(long startTimeMicros) {
    delegate.onExecutionStart(startTimeMicros);
  }

  @Override
  public ExecutionOutcome registerExecution(TestStatus status, long durationMillis) {
    ExecutionOutcome outcome = delegate.registerExecution(status, durationMillis);
    boolean failureSuppressed = status == TestStatus.fail && suppressFailures;
    if (outcome.lastExecution() && outcome.failureSuppressed() == failureSuppressed) {
      return outcome;
    }
    TestStatus finalStatus = failureSuppressed ? TestStatus.pass : status;
    return new FinalizedOutcome(outcome, failureSuppressed, finalStatus);
  }

  @Override
  public boolean shouldPropagateFailure() {
    return delegate.shouldPropagateFailure();
  }

  @Override
  public boolean failedTestReplayApplicable() {
    return delegate.failedTestReplayApplicable();
  }

  private static final class FinalizedOutcome implements ExecutionOutcome {
    private final ExecutionOutcome delegate;
    private final boolean failureSuppressed;
    private final TestStatus finalStatus;

    private FinalizedOutcome(
        ExecutionOutcome delegate, boolean failureSuppressed, TestStatus finalStatus) {
      this.delegate = delegate;
      this.failureSuppressed = failureSuppressed;
      this.finalStatus = finalStatus;
    }

    @Override
    public boolean failureSuppressed() {
      return failureSuppressed;
    }

    @Override
    public boolean lastExecution() {
      return true;
    }

    @Override
    public ExecutionAggregation aggregation() {
      return delegate.aggregation();
    }

    @Override
    public RetryReason retryReason() {
      return delegate.retryReason();
    }

    @Override
    public TestStatus finalStatus() {
      return finalStatus;
    }
  }
}
