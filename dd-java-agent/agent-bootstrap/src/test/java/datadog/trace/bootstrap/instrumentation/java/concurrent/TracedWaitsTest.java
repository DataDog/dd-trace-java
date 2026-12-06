// Copyright 2026 Datadog, Inc.
package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration.TRACED_WAIT_PARK;
import static datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration.TRACED_WAIT_SLEEP;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class TracedWaitsTest {
  private static final long ROOT = 77L;
  private static final long BLOCKER = 0xB10CL;

  private final ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);

  private static TracedWaits.Wait waitOf(int taskId, long rootSpanId, long millisAgo) {
    return new TracedWaits.Wait(
        taskId, rootSpanId, System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(millisAgo));
  }

  @Test
  void aWakeFromAnotherTaskOfTheTraceNamesBothTasks() {
    TracedWaits.exit(
        profiling,
        waitOf(3, ROOT, 50),
        TRACED_WAIT_PARK,
        BLOCKER,
        new TracedWaits.Unblocker(9L, ROOT, 2));

    verify(profiling)
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.eq(TRACED_WAIT_PARK),
            org.mockito.ArgumentMatchers.longThat(
                elapsed -> elapsed >= TimeUnit.MILLISECONDS.toNanos(50)),
            org.mockito.ArgumentMatchers.eq(BLOCKER),
            org.mockito.ArgumentMatchers.eq(9L),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(2));
  }

  @Test
  void aWakeFromAnotherTraceKeepsTheWaitMarksItOutsideTheTraceAndLinksNoTask() {
    TracedWaits.exit(
        profiling,
        waitOf(3, ROOT, 50),
        TRACED_WAIT_PARK,
        BLOCKER,
        new TracedWaits.Unblocker(9L, ROOT + 1, 2));

    verify(profiling)
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.eq(TRACED_WAIT_PARK),
            anyLong(),
            org.mockito.ArgumentMatchers.eq(BLOCKER),
            org.mockito.ArgumentMatchers.eq(9L),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(ProfilingContextIntegration.UNBLOCKED_OUTSIDE_TRACE));
  }

  @Test
  void aWakeFromAnUntracedThreadMarksTheParkOutsideTheTrace() {
    TracedWaits.exit(
        profiling, waitOf(3, ROOT, 50), TRACED_WAIT_PARK, BLOCKER, LockSupportHelper.UNTRACED);

    verify(profiling)
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.eq(TRACED_WAIT_PARK),
            anyLong(),
            org.mockito.ArgumentMatchers.eq(BLOCKER),
            org.mockito.ArgumentMatchers.eq(0L),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(ProfilingContextIntegration.UNBLOCKED_OUTSIDE_TRACE));
  }

  @Test
  void aParkNothingUnparkedIsNotMarkedOutsideTheTrace() {
    TracedWaits.exit(profiling, waitOf(3, ROOT, 50), TRACED_WAIT_PARK, BLOCKER, null);

    verify(profiling)
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.eq(TRACED_WAIT_PARK),
            anyLong(),
            org.mockito.ArgumentMatchers.eq(BLOCKER),
            org.mockito.ArgumentMatchers.eq(0L),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(0));
  }

  @Test
  void onlyAParkCanBeMarkedOutsideTheTrace() {
    TracedWaits.exit(
        profiling, waitOf(3, ROOT, 50), TRACED_WAIT_SLEEP, 0L, LockSupportHelper.UNTRACED);

    verify(profiling)
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.eq(TRACED_WAIT_SLEEP),
            anyLong(),
            org.mockito.ArgumentMatchers.eq(0L),
            org.mockito.ArgumentMatchers.eq(0L),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(0));
  }

  @Test
  void aTaskThatWakesItselfLinksNothing() {
    TracedWaits.exit(
        profiling,
        waitOf(3, ROOT, 50),
        TRACED_WAIT_PARK,
        BLOCKER,
        new TracedWaits.Unblocker(9L, ROOT, 3));

    verify(profiling)
        .recordTracedTaskBlock(
            anyInt(),
            anyLong(),
            anyLong(),
            anyLong(),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(0));
  }

  @Test
  void aTimeoutOrInterruptHasNoUnblocker() {
    TracedWaits.exit(profiling, waitOf(3, ROOT, 50), TRACED_WAIT_SLEEP, 0L);

    verify(profiling)
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.eq(TRACED_WAIT_SLEEP),
            anyLong(),
            org.mockito.ArgumentMatchers.eq(0L),
            org.mockito.ArgumentMatchers.eq(0L),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(0));
  }

  @Test
  void aWaitUnderAMillisecondIsNotReported() {
    TracedWaits.Wait wait = new TracedWaits.Wait(3, ROOT, System.nanoTime());

    TracedWaits.exit(profiling, wait, TRACED_WAIT_PARK, BLOCKER, null);

    verify(profiling, never())
        .recordTracedTaskBlock(anyInt(), anyLong(), anyLong(), anyLong(), anyInt(), anyInt());
  }

  @Test
  void aWaitThatNeverStartedIsNotReported() {
    TracedWaits.exit(profiling, null, TRACED_WAIT_PARK, BLOCKER, null);

    verify(profiling, never())
        .recordTracedTaskBlock(anyInt(), anyLong(), anyLong(), anyLong(), anyInt(), anyInt());
  }

  @Test
  void aProfilerFailureDoesNotReachTheApplication() {
    when(profiling.recordTracedTaskBlock(
            anyInt(), anyLong(), anyLong(), anyLong(), anyInt(), anyInt()))
        .thenThrow(new IllegalStateException("record"));

    assertDoesNotThrow(
        () -> TracedWaits.exit(profiling, waitOf(3, ROOT, 50), TRACED_WAIT_PARK, BLOCKER, null));
  }

  @Test
  void aThreadThatRunsNoSampledTaskStartsNoWait() {
    when(profiling.isTracedTaskBlockEnabled()).thenReturn(true);

    // no CPA task runs in this JVM, so the cheap gate stops the wait before it looks one up
    assertNull(TracedWaits.enter(profiling));
    verify(profiling, never()).isTracedTaskBlockEnabled();
  }

  @Test
  void aMissingIntegrationStartsNoWait() {
    assertNull(TracedWaits.enter(null));
  }

  private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);

  private void exitAt(TracedWaits.Wait wait, TracedWaits.Unblocker unblocker, long endNanos) {
    TracedWaits.exit(profiling, wait, TRACED_WAIT_PARK, BLOCKER, unblocker, endNanos);
  }

  private void verifyLinked(long spanId, int unblockingTaskId) {
    verify(profiling)
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.eq(TRACED_WAIT_PARK),
            anyLong(),
            org.mockito.ArgumentMatchers.eq(BLOCKER),
            org.mockito.ArgumentMatchers.eq(spanId),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(unblockingTaskId));
  }

  @Test
  void anUnparkAtTheEndOfTheWaitStillEndedIt() {
    long start = 1_000L * MS;
    exitAt(
        new TracedWaits.Wait(3, ROOT, start),
        new TracedWaits.Unblocker(9L, ROOT, 2, start + 50 * MS),
        start + 50 * MS);

    verifyLinked(9L, 2);
  }

  @Test
  void anUnparkAfterTheWaitEndedNamesNoUnblocker() {
    long start = 1_000L * MS;
    exitAt(
        new TracedWaits.Wait(3, ROOT, start),
        new TracedWaits.Unblocker(9L, ROOT, 2, start + 50 * MS + 1),
        start + 50 * MS);

    verifyLinked(0L, 0);
  }

  @Test
  void anUnparkAtTheTimeoutOfATimedParkDoesNotEndIt() {
    long start = 1_000L * MS;
    long timeout = 40 * MS;
    exitAt(
        new TracedWaits.Wait(3, ROOT, start, timeout),
        new TracedWaits.Unblocker(9L, ROOT, 2, start + timeout),
        start + 50 * MS);

    verifyLinked(0L, 0);
  }

  @Test
  void anUnparkJustBeforeTheTimeoutOfATimedParkEndedIt() {
    long start = 1_000L * MS;
    long timeout = 40 * MS;
    exitAt(
        new TracedWaits.Wait(3, ROOT, start, timeout),
        new TracedWaits.Unblocker(9L, ROOT, 2, start + timeout - 1),
        start + 50 * MS);

    verifyLinked(9L, 2);
  }

  @Test
  void aParkWithNoTimeoutIsEndedByAnUnparkHoursLater() {
    long start = 1_000L * MS;
    long hours = TimeUnit.HOURS.toNanos(5);
    exitAt(
        new TracedWaits.Wait(3, ROOT, start),
        new TracedWaits.Unblocker(9L, ROOT, 2, start + hours),
        start + hours);

    verifyLinked(9L, 2);
  }

  @Test
  void theOrderOfTimestampsSurvivesTheWrapOfNanoTime() {
    long start = Long.MAX_VALUE - 10 * MS;
    // start + 5 ms and start + 20 ms wrap to negative values
    exitAt(
        new TracedWaits.Wait(3, ROOT, start, 40 * MS),
        new TracedWaits.Unblocker(9L, ROOT, 2, start + 5 * MS),
        start + 20 * MS);
    exitAt(
        new TracedWaits.Wait(3, ROOT, start, 40 * MS),
        new TracedWaits.Unblocker(9L, ROOT, 2, start + 30 * MS),
        start + 20 * MS);

    verify(profiling, org.mockito.Mockito.times(1))
        .recordTracedTaskBlock(
            anyInt(),
            anyLong(),
            anyLong(),
            org.mockito.ArgumentMatchers.eq(9L),
            anyInt(),
            org.mockito.ArgumentMatchers.eq(2));
    verify(profiling, org.mockito.Mockito.times(1))
        .recordTracedTaskBlock(
            anyInt(),
            anyLong(),
            anyLong(),
            org.mockito.ArgumentMatchers.eq(0L),
            anyInt(),
            org.mockito.ArgumentMatchers.eq(0));
  }

  @Test
  void anUnblockerCouldHaveEndedAWaitOnlyBeforeItsEndAndTimeout() {
    TracedWaits.Wait timed = new TracedWaits.Wait(3, ROOT, 0L, 10L);

    assertTrue(new TracedWaits.Unblocker(1L, ROOT, 2, 9L).couldHaveEnded(timed, 20L));
    assertFalse(new TracedWaits.Unblocker(1L, ROOT, 2, 10L).couldHaveEnded(timed, 20L));
    assertFalse(
        new TracedWaits.Unblocker(1L, ROOT, 2, 21L)
            .couldHaveEnded(new TracedWaits.Wait(3, ROOT, 0L), 20L));
  }
}
