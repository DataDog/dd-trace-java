package datadog.trace.civisibility.execution;

import static datadog.trace.api.civisibility.execution.ExecutionAggregation.MIXED;
import static datadog.trace.api.civisibility.execution.ExecutionAggregation.ONLY_FAILED;
import static datadog.trace.api.civisibility.execution.ExecutionAggregation.ONLY_PASSED;
import static datadog.trace.api.civisibility.execution.TestStatus.fail;
import static datadog.trace.api.civisibility.execution.TestStatus.pass;
import static datadog.trace.api.civisibility.telemetry.tag.RetryReason.efd;
import static java.lang.Long.MAX_VALUE;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.execution.TestExecutionTracker.ExecutionOutcome;
import datadog.trace.civisibility.config.ExecutionsByDuration;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class EarlyFlakeDetectionTest {

  @Test
  void efdExitsOnFlake() {
    // setup
    EarlyFlakeDetection executionPolicy =
        new EarlyFlakeDetection(singletonList(new ExecutionsByDuration(MAX_VALUE, 3)), false);

    // when
    ExecutionOutcome outcome = executionPolicy.registerExecution(fail, 0);

    // then
    assertNull(outcome.retryReason());
    assertFalse(outcome.lastExecution());
    assertFalse(outcome.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome.aggregation());
    assertNull(outcome.finalStatus());

    // when
    ExecutionOutcome outcome2 = executionPolicy.registerExecution(pass, 0);

    // then
    assertEquals(efd, outcome2.retryReason());
    assertTrue(outcome2.lastExecution());
    assertFalse(outcome2.failureSuppressed());
    assertEquals(MIXED, outcome2.aggregation());
    assertEquals(fail, outcome2.finalStatus());
  }

  @Test
  void efdFailedAllExecutions() {
    // setup
    EarlyFlakeDetection executionPolicy =
        new EarlyFlakeDetection(singletonList(new ExecutionsByDuration(MAX_VALUE, 3)), false);

    // when
    ExecutionOutcome outcome = executionPolicy.registerExecution(fail, 0);

    // then
    assertNull(outcome.retryReason());
    assertFalse(outcome.lastExecution());
    assertFalse(outcome.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome.aggregation());
    assertNull(outcome.finalStatus());

    // when
    ExecutionOutcome outcome2 = executionPolicy.registerExecution(fail, 0);

    // then
    assertEquals(efd, outcome2.retryReason());
    assertFalse(outcome2.lastExecution());
    assertFalse(outcome2.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome2.aggregation());
    assertNull(outcome2.finalStatus());

    // when
    ExecutionOutcome outcome3 = executionPolicy.registerExecution(fail, 0);

    // then
    assertEquals(efd, outcome3.retryReason());
    assertTrue(outcome3.lastExecution());
    assertFalse(outcome3.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome3.aggregation());
    assertEquals(fail, outcome3.finalStatus());
  }

  @Test
  void efdSucceededAllExecutions() {
    // setup
    EarlyFlakeDetection executionPolicy =
        new EarlyFlakeDetection(singletonList(new ExecutionsByDuration(MAX_VALUE, 3)), false);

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
    assertEquals(efd, outcome2.retryReason());
    assertFalse(outcome2.lastExecution());
    assertFalse(outcome2.failureSuppressed());
    assertEquals(ONLY_PASSED, outcome2.aggregation());
    assertNull(outcome2.finalStatus());

    // when
    ExecutionOutcome outcome3 = executionPolicy.registerExecution(pass, 0);

    // then
    assertEquals(efd, outcome3.retryReason());
    assertTrue(outcome3.lastExecution());
    assertFalse(outcome3.failureSuppressed());
    assertEquals(ONLY_PASSED, outcome3.aggregation());
    assertEquals(pass, outcome3.finalStatus());
  }

  @Test
  void efdAdaptiveRetryCount() {
    List<ExecutionsByDuration> executionsByDuration =
        Arrays.asList(new ExecutionsByDuration(100, 3), new ExecutionsByDuration(MAX_VALUE, 1));

    // when
    EarlyFlakeDetection executionPolicy = new EarlyFlakeDetection(executionsByDuration, false);

    // then
    assertFalse(executionPolicy.registerExecution(fail, 0).lastExecution());
    assertFalse(executionPolicy.registerExecution(fail, 0).lastExecution());
    assertTrue(executionPolicy.registerExecution(fail, 0).lastExecution());

    // when
    executionPolicy = new EarlyFlakeDetection(executionsByDuration, false);

    // then
    assertFalse(executionPolicy.registerExecution(fail, 0).lastExecution());
    // exceed duration, go from "3 retries" bracket to "1 retry" bracket
    assertTrue(executionPolicy.registerExecution(fail, 101).lastExecution());
  }
}
