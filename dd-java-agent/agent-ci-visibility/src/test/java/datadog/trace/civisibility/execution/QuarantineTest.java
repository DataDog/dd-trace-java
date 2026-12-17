package datadog.trace.civisibility.execution;

import static datadog.trace.api.civisibility.execution.ExecutionAggregation.ONLY_FAILED;
import static datadog.trace.api.civisibility.execution.ExecutionAggregation.ONLY_PASSED;
import static datadog.trace.api.civisibility.execution.TestStatus.fail;
import static datadog.trace.api.civisibility.execution.TestStatus.pass;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.execution.TestExecutionTracker.ExecutionOutcome;
import org.junit.jupiter.api.Test;

class QuarantineTest {

  @Test
  void quarantinePassed() {
    // setup
    Quarantine executionPolicy = new Quarantine();

    // when
    ExecutionOutcome outcome = executionPolicy.registerExecution(pass, 0);

    // then
    assertNull(outcome.retryReason());
    assertTrue(outcome.lastExecution());
    assertFalse(outcome.failureSuppressed());
    assertEquals(ONLY_PASSED, outcome.aggregation());
    assertEquals(pass, outcome.finalStatus());
  }

  @Test
  void quarantineFailed() {
    // setup
    Quarantine executionPolicy = new Quarantine();

    // when
    ExecutionOutcome outcome = executionPolicy.registerExecution(fail, 0);

    // then
    assertNull(outcome.retryReason());
    assertTrue(outcome.lastExecution());
    assertTrue(outcome.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome.aggregation());
    assertEquals(pass, outcome.finalStatus());
  }
}
