package datadog.trace.instrumentation.junit5.execution;

import datadog.trace.api.civisibility.execution.ExecutionAggregation;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.api.civisibility.execution.TestStatus;
import datadog.trace.api.civisibility.telemetry.tag.RetryReason;
import javax.annotation.Nullable;

/**
 * Wraps an in-progress {@link TestExecutionTracker} when a later retry attempt cannot construct the
 * next retry task, forcing the current execution to be recorded as the final execution while
 * preserving accumulated retry metadata, counters, and failure suppression state.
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

    @Nullable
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
