package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Extra budget: the JVM-wide bucket and the traces that draw chunks from it. */
class LogicalTaskExtraBudgetTest {
  private static final long TTL = SECONDS.toNanos(60);
  private static final long LRS = 42L;

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();

  private LogicalTraceState trace(
      int budget, ExtraBudget bucket, int maxBudget, int chunk, long deadlineNanos) {
    return new LogicalTraceState(
        sink, LRS, deadlineNanos, budget, 10L, bucket, maxBudget, chunk, LogicalTask.MAX_CHILDREN);
  }

  private LogicalTraceState trace(int budget, ExtraBudget bucket, int maxBudget, int chunk) {
    return trace(budget, bucket, maxBudget, chunk, System.nanoTime() + TTL);
  }

  private static int emitUntilRefused(LogicalTraceState state, int limit) {
    int emitted = 0;
    while (emitted < limit && state.tryEmit()) {
      emitted++;
    }
    return emitted;
  }

  @Test
  void bucketGrantsAWholeChunkOrNothing() {
    ExtraBudget bucket = new ExtraBudget(1000, 500, 0L);

    assertTrue(bucket.take(500, 0L));
    assertTrue(bucket.take(500, 0L));
    assertFalse(bucket.take(1, 0L), "empty");
    assertFalse(bucket.take(500, MILLISECONDS.toNanos(250)), "250 tokens earned, 500 asked");
    assertTrue(bucket.take(500, MILLISECONDS.toNanos(500)), "500 tokens by then, none were lost");
  }

  @Test
  void bucketHoldsAtMostOneSecondOfTheRate() {
    ExtraBudget bucket = new ExtraBudget(1000, 500, 0L);
    assertTrue(bucket.take(1000, 0L));

    assertTrue(bucket.take(1000, SECONDS.toNanos(60)), "a long idle refills to the capacity");
    assertFalse(bucket.take(1, SECONDS.toNanos(60)), "and no further");
  }

  @Test
  void bucketHoldsAtLeastOneChunkWhenTheRateIsBelowIt() {
    ExtraBudget bucket = new ExtraBudget(10, 500, 0L);

    assertTrue(bucket.take(500, 0L));
    assertFalse(bucket.take(500, SECONDS.toNanos(10)), "100 tokens earned in 10 s");
    assertTrue(bucket.take(500, SECONDS.toNanos(50)), "refilled at 10 per second");
  }

  @Test
  void bucketKeepsTokensEarnedBetweenCallsThatEachEarnLessThanOne() {
    ExtraBudget bucket = new ExtraBudget(10, 1, 0L);
    assertTrue(bucket.take(10, 0L));

    assertFalse(bucket.take(1, MILLISECONDS.toNanos(50)), "half a token");
    assertTrue(bucket.take(1, MILLISECONDS.toNanos(100)), "the other half kept its time");
  }

  @Test
  void runningTraceDrawsChunksUpToTheHardMaximum() {
    LogicalTraceState state = trace(3, new ExtraBudget(1000, 4, System.nanoTime()), 100, 4);

    int emitted = emitUntilRefused(state, 1000);

    assertEquals(99, emitted, "100 slots in all, the last one reserved for the root anchor");
    assertTrue(state.budgetExhausted());
    assertEquals(1, state.budget.get(), "a refused call gives its slot back");
    assertEquals(0, emitUntilRefused(state, 1000), "and stays refused");
  }

  @Test
  void traceWithoutABucketKeepsItsFixedBudget() {
    LogicalTraceState state = trace(3, null, 100, 4);

    assertEquals(2, emitUntilRefused(state, 1000));
    assertTrue(state.budgetExhausted());
  }

  @Test
  void traceDrawsNothingOnceItsRootFinished() {
    ExtraBudget bucket = new ExtraBudget(1000, 4, System.nanoTime());
    LogicalTraceState state = trace(3, bucket, 100, 4);
    assertEquals(2, emitUntilRefused(state, 2));
    assertTrue(state.emitRoot(7L, "root.op", 0, 50L));

    assertFalse(state.tryEmit(), "the root finished: late events are not paid for");
    assertTrue(bucket.take(1000, System.nanoTime()), "the bucket is untouched");
  }

  @Test
  void expiredTraceDrawsNothing() {
    ExtraBudget bucket = new ExtraBudget(1000, 4, System.nanoTime());
    LogicalTraceState state = trace(3, bucket, 100, 4, System.nanoTime() - 1);
    state.budget.set(1);

    assertFalse(state.tryEmit());
    assertTrue(bucket.take(1000, System.nanoTime()), "the bucket is untouched");
  }

  @Test
  void tracesShareTheJvmBucketSoOnceItIsEmptyTheNextOneIsTruncated() {
    ExtraBudget bucket = new ExtraBudget(100, 50, System.nanoTime());
    LogicalTraceState first = trace(3, bucket, 10_000, 50);
    LogicalTraceState second = trace(3, bucket, 10_000, 50);

    assertEquals(102, emitUntilRefused(first, 10_000), "its own 2 and both chunks of the bucket");
    assertTrue(first.budgetExhausted());
    assertEquals(2, emitUntilRefused(second, 10_000), "nothing left for the second trace");
    assertTrue(second.budgetExhausted());
  }

  @Test
  void newTaskDrawsExtraBudgetBeforeBeingRefused() {
    ExtraBudget bucket = new ExtraBudget(1000, 4, System.nanoTime());
    LogicalTraceState state = trace(1, bucket, 100, 4);

    assertTrue(state.admitsTask());

    assertFalse(state.budgetExhausted());
    assertEquals(5, state.budget.get());
  }

  @Test
  void engineWithExtraBudgetSamplesTracesThatDrawIt() {
    LogicalTasks engine = new LogicalTasks(sink, 1.0, 3, TTL, 100, 1000, 4);
    LogicalTraceState state = engine.sampleRoot(LRS, 0.0, System.nanoTime());
    assertNotNull(state);

    assertEquals(99, emitUntilRefused(state, 1000));
  }

  @Test
  void engineKeepsTheBudgetFixedWhenTheMaximumIsNotAboveIt() {
    LogicalTasks engine = new LogicalTasks(sink, 1.0, 3, TTL, 3, 1000, 4);
    LogicalTraceState state = engine.sampleRoot(LRS, 0.0, System.nanoTime());
    assertNotNull(state);

    assertEquals(2, emitUntilRefused(state, 1000));
  }

  @Test
  void engineKeepsTheBudgetFixedWhenTheRateIsZero() {
    LogicalTasks engine = new LogicalTasks(sink, 1.0, 3, TTL, 100, 0, 4);
    LogicalTraceState state = engine.sampleRoot(LRS, 0.0, System.nanoTime());
    assertNotNull(state);

    assertEquals(2, emitUntilRefused(state, 1000));
  }
}
