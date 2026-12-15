package datadog.trace.civisibility.execution;

import static datadog.trace.api.civisibility.execution.ExecutionAggregation.MIXED;
import static datadog.trace.api.civisibility.execution.ExecutionAggregation.ONLY_FAILED;
import static datadog.trace.api.civisibility.execution.ExecutionAggregation.ONLY_PASSED;
import static datadog.trace.api.civisibility.execution.TestStatus.fail;
import static datadog.trace.api.civisibility.execution.TestStatus.pass;
import static datadog.trace.api.civisibility.telemetry.tag.RetryReason.atr;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.execution.TestExecutionTracker.ExecutionOutcome;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class AutoTestRetryTest {

  @Test
  void retryUntilSuccessful() {
    // setup
    AutoTestRetry executionPolicy = new AutoTestRetry(3, false, new AtomicInteger());

    // when
    ExecutionOutcome outcome = executionPolicy.registerExecution(fail, 0);

    // then
    assertNull(outcome.retryReason());
    assertFalse(outcome.lastExecution());
    assertTrue(outcome.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome.aggregation());
    assertNull(outcome.finalStatus());

    // when
    ExecutionOutcome outcome2 = executionPolicy.registerExecution(pass, 0);

    // then
    assertEquals(atr, outcome2.retryReason());
    assertTrue(outcome2.lastExecution());
    assertFalse(outcome2.failureSuppressed());
    assertEquals(MIXED, outcome2.aggregation());
    assertEquals(pass, outcome2.finalStatus());
  }

  @Test
  void failAllRetries() {
    // setup
    AutoTestRetry executionPolicy = new AutoTestRetry(3, false, new AtomicInteger());

    // when
    ExecutionOutcome outcome = executionPolicy.registerExecution(fail, 0);

    // then
    assertNull(outcome.retryReason());
    assertFalse(outcome.lastExecution());
    assertTrue(outcome.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome.aggregation());
    assertNull(outcome.finalStatus());

    // when
    ExecutionOutcome outcome2 = executionPolicy.registerExecution(fail, 0);

    // then
    assertEquals(atr, outcome2.retryReason());
    assertFalse(outcome2.lastExecution());
    assertTrue(outcome2.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome2.aggregation());
    assertNull(outcome2.finalStatus());

    // when
    ExecutionOutcome outcome3 = executionPolicy.registerExecution(fail, 0);

    // then
    assertEquals(atr, outcome3.retryReason());
    assertTrue(outcome3.lastExecution());
    assertFalse(outcome3.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome3.aggregation());
    assertEquals(fail, outcome3.finalStatus());
  }

  @Test
  void succeedOnFirstTry() {
    // setup
    AutoTestRetry executionPolicy = new AutoTestRetry(3, false, new AtomicInteger());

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
  void suppressFailures() {
    // setup
    AutoTestRetry executionPolicy = new AutoTestRetry(3, true, new AtomicInteger());

    // when
    ExecutionOutcome outcome = executionPolicy.registerExecution(fail, 0);

    // then
    assertNull(outcome.retryReason());
    assertFalse(outcome.lastExecution());
    assertTrue(outcome.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome.aggregation());
    assertNull(outcome.finalStatus());

    // when
    ExecutionOutcome outcome2 = executionPolicy.registerExecution(fail, 0);

    // then
    assertEquals(atr, outcome2.retryReason());
    assertFalse(outcome2.lastExecution());
    assertTrue(outcome2.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome2.aggregation());
    assertNull(outcome2.finalStatus());

    // when
    ExecutionOutcome outcome3 = executionPolicy.registerExecution(fail, 0);

    // then
    assertEquals(atr, outcome3.retryReason());
    assertTrue(outcome3.lastExecution());
    assertTrue(outcome3.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome3.aggregation());
    assertEquals(pass, outcome3.finalStatus());
  }
}
