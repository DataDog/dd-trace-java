package datadog.trace.api.civisibility.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.trace.api.civisibility.telemetry.tag.RetryReason;
import org.junit.jupiter.api.Test;

class FinalizingExecutionTrackerTest {

  @Test
  void delegatesLifecycleAndMetadataQueries() {
    TestExecutionTracker delegate = mock(TestExecutionTracker.class);
    when(delegate.shouldPropagateFailure()).thenReturn(true);
    when(delegate.failedTestReplayApplicable()).thenReturn(true);

    TestExecutionTracker wrapped = FinalizingExecutionTracker.wrap(delegate, false);
    wrapped.onExecutionStart(12345L);

    verify(delegate).onExecutionStart(12345L);
    assertTrue(wrapped.shouldPropagateFailure());
    assertTrue(wrapped.failedTestReplayApplicable());
  }

  @Test
  void returnsDelegateOutcomeUnchangedWhenAlreadyFinalWithMatchingSuppression() {
    TestExecutionTracker delegate = mock(TestExecutionTracker.class);
    TestExecutionTracker.ExecutionOutcome delegateOutcome =
        outcome(true, true, ExecutionAggregation.ONLY_FAILED, RetryReason.efd, TestStatus.pass);
    when(delegate.registerExecution(TestStatus.fail, 42L)).thenReturn(delegateOutcome);

    TestExecutionTracker wrapped = FinalizingExecutionTracker.wrap(delegate, true);

    assertSame(delegateOutcome, wrapped.registerExecution(TestStatus.fail, 42L));
  }

  @Test
  void finalizesUnsuppressedFailureWhenDelegateExpectedAnotherRetry() {
    TestExecutionTracker delegate = mock(TestExecutionTracker.class);
    TestExecutionTracker.ExecutionOutcome delegateOutcome =
        outcome(true, false, ExecutionAggregation.ONLY_FAILED, RetryReason.efd, null);
    when(delegate.registerExecution(TestStatus.fail, 10L)).thenReturn(delegateOutcome);

    TestExecutionTracker wrapped = FinalizingExecutionTracker.wrap(delegate, false);
    TestExecutionTracker.ExecutionOutcome finalized =
        wrapped.registerExecution(TestStatus.fail, 10L);

    assertTrue(finalized.lastExecution());
    assertFalse(finalized.failureSuppressed());
    assertEquals(TestStatus.fail, finalized.finalStatus());
    assertEquals(ExecutionAggregation.ONLY_FAILED, finalized.aggregation());
    assertEquals(RetryReason.efd, finalized.retryReason());
  }

  @Test
  void finalizesSuppressedFailureWhenDelegateWasAlreadyFinalWithUnsuppressedOutcome() {
    TestExecutionTracker delegate = mock(TestExecutionTracker.class);
    TestExecutionTracker.ExecutionOutcome delegateOutcome =
        outcome(false, true, ExecutionAggregation.MIXED, RetryReason.atr, TestStatus.fail);
    when(delegate.registerExecution(TestStatus.fail, 15L)).thenReturn(delegateOutcome);

    TestExecutionTracker wrapped = FinalizingExecutionTracker.wrap(delegate, true);
    TestExecutionTracker.ExecutionOutcome finalized =
        wrapped.registerExecution(TestStatus.fail, 15L);

    assertTrue(finalized.lastExecution());
    assertTrue(finalized.failureSuppressed());
    assertEquals(TestStatus.pass, finalized.finalStatus());
    assertEquals(ExecutionAggregation.MIXED, finalized.aggregation());
    assertEquals(RetryReason.atr, finalized.retryReason());
  }

  @Test
  void finalizesNonFailureWithoutSuppressingEvenWhenSuppressFailuresIsTrue() {
    TestExecutionTracker delegate = mock(TestExecutionTracker.class);
    TestExecutionTracker.ExecutionOutcome delegateOutcome =
        outcome(false, false, ExecutionAggregation.ONLY_PASSED, null, null);
    when(delegate.registerExecution(TestStatus.skip, 5L)).thenReturn(delegateOutcome);

    TestExecutionTracker wrapped = FinalizingExecutionTracker.wrap(delegate, true);
    TestExecutionTracker.ExecutionOutcome finalized =
        wrapped.registerExecution(TestStatus.skip, 5L);

    assertTrue(finalized.lastExecution());
    assertFalse(finalized.failureSuppressed());
    assertEquals(TestStatus.skip, finalized.finalStatus());
    assertEquals(ExecutionAggregation.ONLY_PASSED, finalized.aggregation());
    assertNull(finalized.retryReason());
  }

  private static TestExecutionTracker.ExecutionOutcome outcome(
      boolean failureSuppressed,
      boolean lastExecution,
      ExecutionAggregation aggregation,
      RetryReason retryReason,
      TestStatus finalStatus) {
    TestExecutionTracker.ExecutionOutcome outcome =
        mock(TestExecutionTracker.ExecutionOutcome.class);
    when(outcome.failureSuppressed()).thenReturn(failureSuppressed);
    when(outcome.lastExecution()).thenReturn(lastExecution);
    when(outcome.aggregation()).thenReturn(aggregation);
    when(outcome.retryReason()).thenReturn(retryReason);
    when(outcome.finalStatus()).thenReturn(finalStatus);
    return outcome;
  }
}
