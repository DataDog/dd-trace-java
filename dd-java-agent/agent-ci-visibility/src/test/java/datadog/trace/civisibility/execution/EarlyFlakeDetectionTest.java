package datadog.trace.civisibility.execution;

import static datadog.trace.api.civisibility.execution.ExecutionAggregation.MIXED;
import static datadog.trace.api.civisibility.execution.ExecutionAggregation.ONLY_FAILED;
import static datadog.trace.api.civisibility.execution.ExecutionAggregation.ONLY_PASSED;
import static datadog.trace.api.civisibility.execution.TestStatus.fail;
import static datadog.trace.api.civisibility.execution.TestStatus.pass;
import static datadog.trace.api.civisibility.execution.TestStatus.skip;
import static datadog.trace.api.civisibility.telemetry.tag.RetryReason.efd;
import static java.lang.Long.MAX_VALUE;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.execution.TestExecutionTracker.ExecutionOutcome;
import datadog.trace.api.time.SystemTimeSource;
import datadog.trace.civisibility.config.ExecutionsByDuration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class EarlyFlakeDetectionTest {

  @Test
  void efdExitsOnFlake() {
    // setup
    EarlyFlakeDetection executionPolicy =
        new EarlyFlakeDetection(singletonList(new ExecutionsByDuration(MAX_VALUE, 3)), false);

    // when
    assertTrue(executionPolicy.suppressFailures());
    assertTrue(executionPolicy.suppressFailures(0));
    ExecutionOutcome outcome = executionPolicy.registerExecution(fail, 0);

    // then
    assertNull(outcome.retryReason());
    assertFalse(outcome.lastExecution());
    assertTrue(outcome.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome.aggregation());
    assertNull(outcome.finalStatus());
    assertTrue(executionPolicy.applicable());

    // when
    ExecutionOutcome outcome2 = executionPolicy.registerExecution(pass, 0);

    // then
    assertEquals(efd, outcome2.retryReason());
    assertTrue(outcome2.lastExecution());
    assertFalse(outcome2.failureSuppressed());
    assertEquals(MIXED, outcome2.aggregation());
    assertEquals(pass, outcome2.finalStatus());
    assertFalse(executionPolicy.applicable());
  }

  @Test
  void efdExitsOnFlakePassThenFail() {
    // setup
    EarlyFlakeDetection executionPolicy =
        new EarlyFlakeDetection(singletonList(new ExecutionsByDuration(MAX_VALUE, 3)), false);

    // when: first execution passes
    assertTrue(executionPolicy.suppressFailures());
    assertFalse(executionPolicy.suppressFailuresOnLastExecution());
    ExecutionOutcome outcome = executionPolicy.registerExecution(pass, 0);

    // then
    assertNull(outcome.retryReason());
    assertFalse(outcome.lastExecution());
    assertFalse(outcome.failureSuppressed());
    assertEquals(ONLY_PASSED, outcome.aggregation());
    assertNull(outcome.finalStatus());
    assertTrue(executionPolicy.applicable());
    assertTrue(executionPolicy.suppressFailures());
    assertTrue(executionPolicy.suppressFailuresOnLastExecution());

    // when: second execution fails
    assertTrue(executionPolicy.suppressFailures(0));
    ExecutionOutcome outcome2 = executionPolicy.registerExecution(fail, 0);

    // then: failure is suppressed and final status is pass
    assertEquals(efd, outcome2.retryReason());
    assertTrue(outcome2.lastExecution());
    assertTrue(outcome2.failureSuppressed());
    assertEquals(MIXED, outcome2.aggregation());
    assertEquals(pass, outcome2.finalStatus());
    assertFalse(executionPolicy.applicable());
    assertTrue(executionPolicy.suppressFailures());
  }

  @Test
  void efdPassThenPassThenFailSuppressesFinalFailure() {
    EarlyFlakeDetection executionPolicy =
        new EarlyFlakeDetection(singletonList(new ExecutionsByDuration(MAX_VALUE, 3)), false);

    assertFalse(executionPolicy.registerExecution(pass, 0).lastExecution());
    assertFalse(executionPolicy.registerExecution(pass, 0).lastExecution());

    // Even on the final execution in the budget, an earlier pass suppresses failure.
    assertTrue(executionPolicy.suppressFailures());
    assertTrue(executionPolicy.suppressFailures(MAX_VALUE));
    assertTrue(executionPolicy.suppressFailuresOnLastExecution());

    ExecutionOutcome outcome3 = executionPolicy.registerExecution(fail, 0);
    assertEquals(efd, outcome3.retryReason());
    assertTrue(outcome3.lastExecution());
    assertTrue(outcome3.failureSuppressed());
    assertEquals(MIXED, outcome3.aggregation());
    assertEquals(pass, outcome3.finalStatus());
    assertFalse(executionPolicy.applicable());
  }

  @Test
  void efdFailedAllExecutions() {
    // setup
    EarlyFlakeDetection executionPolicy =
        new EarlyFlakeDetection(singletonList(new ExecutionsByDuration(MAX_VALUE, 3)), false);

    // when
    assertTrue(executionPolicy.suppressFailures());
    assertTrue(executionPolicy.suppressFailures(0));
    ExecutionOutcome outcome = executionPolicy.registerExecution(fail, 0);

    // then
    assertNull(outcome.retryReason());
    assertFalse(outcome.lastExecution());
    assertTrue(outcome.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome.aggregation());
    assertNull(outcome.finalStatus());

    // when
    assertTrue(executionPolicy.suppressFailures());
    assertTrue(executionPolicy.suppressFailures(0));
    ExecutionOutcome outcome2 = executionPolicy.registerExecution(fail, 0);

    // then
    assertEquals(efd, outcome2.retryReason());
    assertFalse(outcome2.lastExecution());
    assertTrue(outcome2.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome2.aggregation());
    assertNull(outcome2.finalStatus());

    // when: final attempt must not suppress failure
    assertFalse(executionPolicy.suppressFailures());
    assertFalse(executionPolicy.suppressFailures(0));
    assertFalse(executionPolicy.suppressFailuresOnLastExecution());
    ExecutionOutcome outcome3 = executionPolicy.registerExecution(fail, 0);

    // then
    assertEquals(efd, outcome3.retryReason());
    assertTrue(outcome3.lastExecution());
    assertFalse(outcome3.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome3.aggregation());
    assertEquals(fail, outcome3.finalStatus());
  }

  @Test
  void efdQuarantinedFailedAllExecutions() {
    EarlyFlakeDetection executionPolicy =
        new EarlyFlakeDetection(singletonList(new ExecutionsByDuration(MAX_VALUE, 3)), true);

    assertTrue(executionPolicy.suppressFailuresOnLastExecution());

    ExecutionOutcome outcome = executionPolicy.registerExecution(fail, 0);
    assertFalse(outcome.lastExecution());
    assertTrue(outcome.failureSuppressed());
    assertNull(outcome.finalStatus());

    ExecutionOutcome outcome2 = executionPolicy.registerExecution(fail, 0);
    assertFalse(outcome2.lastExecution());
    assertTrue(outcome2.failureSuppressed());
    assertNull(outcome2.finalStatus());

    assertTrue(executionPolicy.suppressFailures());
    assertTrue(executionPolicy.suppressFailures(MAX_VALUE));
    ExecutionOutcome outcome3 = executionPolicy.registerExecution(fail, 0);
    assertEquals(efd, outcome3.retryReason());
    assertTrue(outcome3.lastExecution());
    assertTrue(outcome3.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome3.aggregation());
    assertEquals(pass, outcome3.finalStatus());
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
    assertTrue(executionPolicy.suppressFailures(0));
    assertFalse(executionPolicy.registerExecution(fail, 0).lastExecution());
    // exceed duration, go from "3 retries" bracket to "1 retry" bracket
    assertFalse(executionPolicy.suppressFailures(101));
    ExecutionOutcome slowSecond = executionPolicy.registerExecution(fail, 101);
    assertTrue(slowSecond.lastExecution());
    assertFalse(slowSecond.failureSuppressed());
    assertEquals(fail, slowSecond.finalStatus());
  }

  @Test
  void efdVerySlowFailingExecutionIsNotSuppressedOrRetried() {
    List<ExecutionsByDuration> executionsByDuration =
        singletonList(new ExecutionsByDuration(100, 3));
    EarlyFlakeDetection executionPolicy = new EarlyFlakeDetection(executionsByDuration, false);

    assertTrue(executionPolicy.suppressFailures());
    assertFalse(executionPolicy.suppressFailures(101));

    ExecutionOutcome outcome = executionPolicy.registerExecution(fail, 101);
    assertNull(outcome.retryReason());
    assertTrue(outcome.lastExecution());
    assertFalse(outcome.failureSuppressed());
    assertEquals(ONLY_FAILED, outcome.aggregation());
    assertEquals(fail, outcome.finalStatus());
    assertFalse(executionPolicy.applicable());
  }

  @Test
  void efdDurationBoundaryRaceSchedulesFinalUnsuppressedAttempt() {
    List<ExecutionsByDuration> executionsByDuration =
        singletonList(new ExecutionsByDuration(100, 3));
    EarlyFlakeDetection executionPolicy = new EarlyFlakeDetection(executionsByDuration, false);

    // Failure handled just inside the threshold (suppressed), then span finishes just past it.
    assertTrue(executionPolicy.suppressFailures(100));
    ExecutionOutcome first = executionPolicy.registerExecution(fail, 101);
    assertFalse(first.lastExecution());
    assertTrue(first.failureSuppressed());
    assertTrue(executionPolicy.applicable());

    // Final attempt must run unsuppressed so an all-failing test cannot pass the build.
    assertFalse(executionPolicy.suppressFailures());
    assertFalse(executionPolicy.suppressFailures(101));
    ExecutionOutcome second = executionPolicy.registerExecution(fail, 101);
    assertEquals(efd, second.retryReason());
    assertTrue(second.lastExecution());
    assertFalse(second.failureSuppressed());
    assertEquals(ONLY_FAILED, second.aggregation());
    assertEquals(fail, second.finalStatus());
    assertFalse(executionPolicy.applicable());
  }

  @Test
  void efdSkippedTest() {
    EarlyFlakeDetection executionPolicy =
        new EarlyFlakeDetection(singletonList(new ExecutionsByDuration(MAX_VALUE, 3)), false);

    ExecutionOutcome outcome = executionPolicy.registerExecution(skip, 0);
    assertNull(outcome.retryReason());
    assertTrue(outcome.lastExecution());
    assertFalse(outcome.failureSuppressed());
    assertEquals(ONLY_PASSED, outcome.aggregation());
    assertEquals(skip, outcome.finalStatus());
    assertFalse(executionPolicy.applicable());
    assertFalse(executionPolicy.hasSuppressedFailure());
    assertFalse(executionPolicy.shouldPropagateFailure());
  }

  @Test
  void efdFailThenSkipPropagatesFailure() {
    EarlyFlakeDetection executionPolicy =
        new EarlyFlakeDetection(singletonList(new ExecutionsByDuration(MAX_VALUE, 3)), false);

    assertTrue(executionPolicy.suppressFailures(0));
    ExecutionOutcome first = executionPolicy.registerExecution(fail, 0);
    assertFalse(first.lastExecution());
    assertTrue(first.failureSuppressed());
    assertTrue(executionPolicy.applicable());
    assertTrue(executionPolicy.hasSuppressedFailure());
    assertFalse(executionPolicy.shouldPropagateFailure());

    ExecutionOutcome second = executionPolicy.registerExecution(skip, 0);
    assertEquals(efd, second.retryReason());
    assertTrue(second.lastExecution());
    assertFalse(second.failureSuppressed());
    assertEquals(MIXED, second.aggregation());
    assertEquals(fail, second.finalStatus());
    assertFalse(executionPolicy.applicable());
    assertFalse(executionPolicy.suppressFailures());
    assertFalse(executionPolicy.suppressFailures(0));
    assertTrue(executionPolicy.hasSuppressedFailure());
    assertTrue(executionPolicy.shouldPropagateFailure());
  }

  @Test
  void efdQuarantinedFailThenSkipDoesNotPropagateFailure() {
    EarlyFlakeDetection executionPolicy =
        new EarlyFlakeDetection(singletonList(new ExecutionsByDuration(MAX_VALUE, 3)), true);

    assertTrue(executionPolicy.suppressFailures(0));
    assertFalse(executionPolicy.registerExecution(fail, 0).lastExecution());

    ExecutionOutcome second = executionPolicy.registerExecution(skip, 0);
    assertTrue(second.lastExecution());
    assertEquals(pass, second.finalStatus());
    assertFalse(executionPolicy.hasSuppressedFailure());
    assertFalse(executionPolicy.shouldPropagateFailure());
  }

  @Test
  void efdSuppressCurrentFailureUsesExecutionStartTimestamp() {
    List<ExecutionsByDuration> executionsByDuration =
        singletonList(new ExecutionsByDuration(100, 3));
    EarlyFlakeDetection executionPolicy = new EarlyFlakeDetection(executionsByDuration, false);

    long nowMicros = SystemTimeSource.INSTANCE.getCurrentTimeMicros();
    executionPolicy.onExecutionStart(nowMicros);
    assertTrue(executionPolicy.suppressCurrentFailure(MAX_VALUE));

    executionPolicy.onExecutionStart(nowMicros - TimeUnit.MILLISECONDS.toMicros(500));
    assertFalse(executionPolicy.suppressCurrentFailure(0));
  }
}
