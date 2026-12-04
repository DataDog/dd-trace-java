package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** The root anchor of a truncated trace tells from when the trace is partial. */
class LogicalTaskTruncationTest {
  private static final long TTL = SECONDS.toNanos(60);
  private static final long LRS = 42L;

  /** Records each anchor as {budgetExhausted, truncatedAtTicks}; every tick read is the next. */
  private static final class AnchorSink implements LogicalTaskSink {
    final AtomicLong ticks = new AtomicLong(500);
    final List<long[]> anchors = new ArrayList<>();

    @Override
    public long currentTicks() {
      return ticks.incrementAndGet();
    }

    @Override
    public void setCurrentTaskId(int taskId) {}

    @Override
    public void recordLogicalTask(
        long localRootSpanId,
        long spanId,
        int taskId,
        String taskType,
        String poolId,
        long readyTicks,
        long startTicks,
        long endTicks,
        byte flags) {}

    @Override
    public void recordRootAnchor(
        long localRootSpanId,
        long spanId,
        String taskType,
        long startTicks,
        long endTicks,
        boolean budgetExhausted,
        long truncatedAtTicks) {
      anchors.add(new long[] {budgetExhausted ? 1 : 0, truncatedAtTicks});
    }

    @Override
    public void recordLogicalEdge(long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {}
  }

  private final AnchorSink sink = new AnchorSink();

  private LogicalTraceState trace(int budget, long deadlineNanos) {
    return new LogicalTraceState(sink, LRS, deadlineNanos, budget, 10L);
  }

  @Test
  void anchorCarriesTheTickOfTheFirstRefusedEvent() {
    LogicalTraceState state = trace(3, System.nanoTime() + TTL);
    assertTrue(state.tryEmit());
    assertTrue(state.tryEmit());
    assertEquals(0, state.truncatedAtTicks());

    assertFalse(state.tryEmit());
    long first = state.truncatedAtTicks();
    assertFalse(state.tryEmit());

    assertEquals(501, first, "the tick read at the first refusal");
    assertEquals(first, state.truncatedAtTicks(), "later refusals keep it");
    assertTrue(state.emitRoot(7L, "root.op", 0, 50L));
    assertArrayEquals(new long[] {1, first}, sink.anchors.get(0));
  }

  @Test
  void refusedTaskStampsTheTruncationToo() {
    LogicalTraceState state = trace(1, System.nanoTime() + TTL);

    assertFalse(state.admitsTask());

    assertEquals(501, state.truncatedAtTicks());
    state.emitRoot(7L, "root.op", 0, 50L);
    assertArrayEquals(new long[] {1, 501}, sink.anchors.get(0));
  }

  @Test
  void traceWithinItsBudgetHasNoTruncationTick() {
    LogicalTraceState state = trace(3, System.nanoTime() + TTL);
    assertTrue(state.tryEmit());

    state.emitRoot(7L, "root.op", 0, 50L);

    assertArrayEquals(new long[] {0, 0}, sink.anchors.get(0));
  }

  @Test
  void refusalPastTheDeadlineStampsNothing() {
    LogicalTraceState state = trace(3, System.nanoTime() - 1);

    assertFalse(state.tryEmit());

    assertEquals(0, state.truncatedAtTicks());
    assertEquals(0, sink.ticks.get() - 500, "no tick was read");
  }

  @Test
  void sinkWithoutTheTickRecordsTheAnchorLikeBefore() {
    RecordingLogicalTaskSink recording = new RecordingLogicalTaskSink();

    recording.recordRootAnchor(LRS, 7L, "root.op", 10L, 50L, true, 30L);

    assertEquals(1, recording.tasks.size());
    assertEquals(10L, recording.tasks.get(0)[5], "ready at its start: the default drops the tick");
    assertEquals(10L, recording.tasks.get(0)[6]);
    assertEquals(50L, recording.tasks.get(0)[7]);
  }
}
