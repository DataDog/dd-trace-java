package datadog.trace.civisibility.test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

public class ExecutionResults {

  private final LongAdder testsSkippedByItr = new LongAdder();
  private final AtomicBoolean hasFailedTestReplayTests = new AtomicBoolean();
  private final LongAdder coverageErrors = new LongAdder();

  public void incrementTestsSkippedByItr() {
    testsSkippedByItr.increment();
  }

  public long getTestsSkippedByItr() {
    return testsSkippedByItr.sum();
  }

  public void setHasFailedTestReplayTests() {
    this.hasFailedTestReplayTests.set(true);
  }

  public boolean hasFailedTestReplayTests() {
    return hasFailedTestReplayTests.get();
  }

  /** Counts an error of per-test code coverage that was caught so that it did not affect a test. */
  public void incrementCoverageErrors() {
    coverageErrors.increment();
  }

  public long getCoverageErrors() {
    return coverageErrors.sum();
  }
}
