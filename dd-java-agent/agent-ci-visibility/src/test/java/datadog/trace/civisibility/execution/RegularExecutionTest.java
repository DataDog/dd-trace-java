package datadog.trace.civisibility.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.execution.ExecutionAggregation;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestExecutionTracker.ExecutionOutcome;
import datadog.trace.api.civisibility.execution.TestStatus;
import org.tabletest.junit.TableTest;

class RegularExecutionTest {

  @TableTest({
    "scenario | status | expectedResults",
    "passed   | pass   | ONLY_PASSED    ",
    "failed   | fail   | ONLY_FAILED    ",
    "skipped  | skip   | ONLY_PASSED    "
  })
  void regularExecutionOutcome(TestStatus status, ExecutionAggregation expectedResults) {
    // setup
    TestExecutionPolicy executionPolicy = Regular.INSTANCE;

    // when
    ExecutionOutcome outcome = executionPolicy.registerExecution(status, 0);

    // then
    assertNull(outcome.retryReason());
    assertTrue(outcome.lastExecution());
    assertFalse(outcome.failureSuppressed());
    assertEquals(expectedResults, outcome.aggregation());
    assertEquals(status, outcome.finalStatus());
  }
}
