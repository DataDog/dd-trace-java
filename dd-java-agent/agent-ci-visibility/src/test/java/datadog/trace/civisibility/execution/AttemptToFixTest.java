package datadog.trace.civisibility.execution;

import static datadog.trace.api.civisibility.execution.ExecutionAggregation.ONLY_FAILED;
import static datadog.trace.api.civisibility.execution.ExecutionAggregation.ONLY_PASSED;
import static datadog.trace.api.civisibility.execution.TestStatus.fail;
import static datadog.trace.api.civisibility.execution.TestStatus.pass;
import static datadog.trace.api.civisibility.execution.TestStatus.skip;
import static datadog.trace.api.civisibility.telemetry.tag.RetryReason.attemptToFix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.execution.TestExecutionTracker.ExecutionOutcome;
import org.junit.jupiter.api.Test;

class AttemptToFixTest {

  @Test
  void attemptToFixWithoutRetriesFailsConclusively() {
    AttemptToFix policy = new AttemptToFix(3, false);
    assertTrue(policy.applicable());
    assertFalse(policy.suppressFailures());

    ExecutionOutcome outcome = policy.registerExecution(fail, 0);

    assertNull(outcome.retryReason());
    assertTrue(outcome.lastExecution());
    assertFalse(outcome.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome.aggregation());
    assertEquals(fail, outcome.finalStatus());
    assertTrue(policy.hasConclusiveResult());
    assertFalse(policy.applicable());
  }

  @Test
  void attemptToFixWithoutRetriesPassIsInconclusiveWhenMultipleRequired() {
    AttemptToFix policy = new AttemptToFix(3, false);
    assertTrue(policy.applicable());
    assertFalse(policy.suppressFailures());

    ExecutionOutcome outcome = policy.registerExecution(pass, 0);

    assertNull(outcome.retryReason());
    assertTrue(outcome.lastExecution());
    assertFalse(outcome.failureSuppressed());
    assertEquals(ONLY_PASSED, outcome.aggregation());
    assertEquals(pass, outcome.finalStatus());
    assertFalse(policy.hasConclusiveResult());
    assertFalse(policy.applicable());
  }

  @Test
  void attemptToFixWithoutRetriesPassIsConclusiveWhenSingleExecutionRequired() {
    AttemptToFix policy = new AttemptToFix(1, false);
    assertTrue(policy.applicable());

    ExecutionOutcome outcome = policy.registerExecution(pass, 0);

    assertTrue(outcome.lastExecution());
    assertEquals(pass, outcome.finalStatus());
    assertTrue(policy.hasConclusiveResult());
    assertFalse(policy.applicable());
  }

  @Test
  void skippedLastAttemptDoesNotEstablishSuccess() {
    AttemptToFix policy = new AttemptToFix(2);
    policy.registerExecution(pass, 0);

    ExecutionOutcome outcome = policy.registerExecution(skip, 0);

    assertTrue(outcome.lastExecution());
    assertEquals(skip, outcome.finalStatus());
    assertFalse(policy.hasConclusiveResult());
  }

  @Test
  void attemptToFixExitsOnFailure() {
    // setup
    AttemptToFix executionPolicy = new AttemptToFix(3);

    // when
    ExecutionOutcome outcome = executionPolicy.registerExecution(fail, 0);

    // then
    assertNull(outcome.retryReason());
    assertTrue(outcome.lastExecution());
    assertFalse(outcome.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome.aggregation());
    assertEquals(fail, outcome.finalStatus());
    assertTrue(executionPolicy.hasConclusiveResult());
  }

  @Test
  void attemptToFixSucceededAllExecutions() {
    // setup
    AttemptToFix executionPolicy = new AttemptToFix(3);

    // when
    ExecutionOutcome outcome = executionPolicy.registerExecution(pass, 0);

    // then
    assertNull(outcome.retryReason());
    assertFalse(outcome.lastExecution());
    assertFalse(outcome.failureSuppressed());
    assertEquals(ONLY_PASSED, outcome.aggregation());
    assertNull(outcome.finalStatus());

    // when
    ExecutionOutcome outcome2 = executionPolicy.registerExecution(pass, 0);

    // then
    assertEquals(attemptToFix, outcome2.retryReason());
    assertFalse(outcome2.lastExecution());
    assertFalse(outcome2.failureSuppressed());
    assertEquals(ONLY_PASSED, outcome2.aggregation());
    assertNull(outcome2.finalStatus());

    // when
    ExecutionOutcome outcome3 = executionPolicy.registerExecution(pass, 0);

    // then
    assertEquals(attemptToFix, outcome3.retryReason());
    assertTrue(outcome3.lastExecution());
    assertFalse(outcome3.failureSuppressed());
    assertEquals(ONLY_PASSED, outcome3.aggregation());
    assertEquals(pass, outcome3.finalStatus());
    assertTrue(executionPolicy.hasConclusiveResult());
  }
}
