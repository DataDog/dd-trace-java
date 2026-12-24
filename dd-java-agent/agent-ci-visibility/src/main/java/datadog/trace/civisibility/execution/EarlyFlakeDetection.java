package datadog.trace.civisibility.execution;

import datadog.trace.api.civisibility.execution.ExecutionAggregation;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestStatus;
import datadog.trace.api.civisibility.telemetry.tag.RetryReason;
import datadog.trace.civisibility.config.ExecutionsByDuration;
import java.util.List;

/**
 * Execution policy for Early Flake Detection. Runs a new or modified test case multiple times to
 * determine if it is flaky. The number of executions depends on test duration. Stops retrying once
 * flakiness is detected (mixed pass/fail results).
 */
public class EarlyFlakeDetection implements TestExecutionPolicy {

  private final boolean suppressFailures;
  private final List<ExecutionsByDuration> executionsByDuration;
  private int executions;
  private int maxExecutions;
  private ExecutionAggregation results;
  private TestStatus lastStatus;
  private boolean passed;
  private boolean suppressedPendingRetry;

  public EarlyFlakeDetection(
      List<ExecutionsByDuration> executionsByDuration, boolean suppressFailures) {
    this.suppressFailures = suppressFailures;
    this.executionsByDuration = executionsByDuration;
    this.executions = 0;
    this.maxExecutions = getExecutions(0);
    this.results = ExecutionAggregation.NONE;
  }

  @Override
  public ExecutionOutcome registerExecution(TestStatus status, long durationMillis) {
    boolean wasSuppressedPendingRetry = suppressedPendingRetry;
    suppressedPendingRetry = false;
    lastStatus = status;
    if (status == TestStatus.pass) {
      passed = true;
    }
    ++executions;
    results = results.withExecution(status);
    int maxExecutionsForGivenDuration = getExecutions(durationMillis);
    maxExecutions = Math.min(maxExecutions, maxExecutionsForGivenDuration);

    if (status == TestStatus.fail
        && wasSuppressedPendingRetry
        && !suppressFailures
        && !passed
        && executions >= maxExecutions) {
      // The framework already suppressed this failure expecting another attempt (e.g. a
      // duration-threshold boundary crossed between failure handling and span completion).
      // Schedule one final unsuppressed attempt so an all-failing test cannot pass the build.
      maxExecutions = executions + 1;
    }

    boolean lastExecution = !retriesLeft();
    boolean retry = executions > 1;
    boolean failureSuppressed =
        status == TestStatus.fail && (!lastExecution || passed || suppressFailures);
    TestStatus finalStatus = null;
    if (lastExecution) {
      if (results == ExecutionAggregation.ONLY_PASSED && !passed) {
        finalStatus = TestStatus.skip;
      } else if (passed || suppressFailures) {
        finalStatus = TestStatus.pass;
      } else {
        finalStatus = TestStatus.fail;
      }
    }

    return new ExecutionOutcomeImpl(
        failureSuppressed, lastExecution, results, retry ? RetryReason.efd : null, finalStatus);
  }

  private boolean retriesLeft() {
    // skipped tests should not be retried and stop once flakiness is detected
    return lastStatus != TestStatus.skip
        && executions < maxExecutions
        && results != ExecutionAggregation.MIXED;
  }

  @Override
  public boolean applicable() {
    return retriesLeft();
  }

  @Override
  public boolean suppressFailures() {
    // Suppress failures if quarantined, an earlier execution passed, or retries remain;
    // the +1 is because this method is called _before_ subsequent execution is registered.
    return suppressFailures || passed || executions + 1 < maxExecutions;
  }

  @Override
  public boolean suppressFailures(long durationMillis) {
    if (suppressFailures || passed) {
      return true;
    }
    int effectiveMaxExecutions = Math.min(maxExecutions, getExecutions(durationMillis));
    boolean suppressed = executions + 1 < effectiveMaxExecutions;
    suppressedPendingRetry = suppressed;
    return suppressed;
  }

  @Override
  public boolean suppressFailuresOnLastExecution() {
    return suppressFailures || passed;
  }

  private int getExecutions(long durationMillis) {
    for (ExecutionsByDuration e : executionsByDuration) {
      if (durationMillis <= e.getDurationMillis()) {
        return e.getExecutions();
      }
    }
    return 0;
  }

  @Override
  public boolean failedTestReplayApplicable() {
    return false;
  }
}
