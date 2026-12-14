package datadog.trace.civisibility.execution;

import datadog.trace.api.civisibility.execution.ExecutionAggregation;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestStatus;
import java.util.function.IntConsumer;
import javax.annotation.Nullable;

/**
 * Execution policy for quarantined tests. Runs a test case once. If it fails, suppresses the
 * failure so that the build status is not affected.
 */
public class Quarantine implements TestExecutionPolicy {

  private boolean testExecuted;

  /** Retain retry history once started. For a single execution only quarantine still applies. */
  @Nullable
  static TestExecutionPolicy fallback(
      TestExecutionPolicy policy, int executions, boolean quarantined, IntConsumer setLimit) {
    if (executions > 0) {
      setLimit.accept(executions + 1);
      return policy;
    }
    return quarantined ? new Quarantine() : null;
  }

  @Override
  public ExecutionOutcome registerExecution(TestStatus status, long durationMillis) {
    testExecuted = true;
    return new ExecutionOutcomeImpl(
        status == TestStatus.fail,
        testExecuted,
        ExecutionAggregation.NONE.withExecution(status),
        null,
        status == TestStatus.fail ? TestStatus.pass : status);
  }

  @Override
  public boolean applicable() {
    return !testExecuted;
  }

  @Override
  public boolean allowsRetries() {
    return false;
  }

  @Override
  public TestExecutionPolicy withoutRetries() {
    return this;
  }

  @Override
  public boolean suppressFailures() {
    return true;
  }

  @Override
  public boolean failedTestReplayApplicable() {
    return false;
  }
}
