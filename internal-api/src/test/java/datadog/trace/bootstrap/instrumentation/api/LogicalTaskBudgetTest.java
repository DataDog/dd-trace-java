package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class LogicalTaskBudgetTest {
  private static final long TTL = SECONDS.toNanos(60);
  private static final long LRS = 42L;

  /** Records each root anchor as {spanId, taskType, start, end, budgetExhausted}. */
  private static final class AnchorSink implements LogicalTaskSink {
    final List<Object[]> anchors = new ArrayList<>();
    final List<Object[]> tasks = new ArrayList<>();
    int edges;

    @Override
    public long currentTicks() {
      return 0;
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
        byte flags) {
      tasks.add(new Object[] {taskId, flags});
    }

    @Override
    public void recordRootAnchor(
        long localRootSpanId,
        long spanId,
        String taskType,
        long startTicks,
        long endTicks,
        boolean budgetExhausted) {
      anchors.add(new Object[] {spanId, taskType, startTicks, endTicks, budgetExhausted});
    }

    @Override
    public void recordLogicalEdge(long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
      edges++;
    }
  }

  private final AnchorSink sink = new AnchorSink();

  private LogicalTraceState trace(int budget) {
    return new LogicalTraceState(sink, LRS, System.nanoTime() + TTL, budget, 10L);
  }

  @Test
  void traceWithinItsBudgetHasAnUnflaggedAnchor() {
    LogicalTraceState state = trace(3);

    assertTrue(state.tryEmit());
    assertTrue(state.tryEmit(), "the last regular slot is still within the budget");
    assertTrue(state.emitRoot(7L, "root.op", 0, 50L));

    assertFalse(state.budgetExhausted());
    assertEquals(1, sink.anchors.size());
    assertArrayEquals(new Object[] {7L, "root.op", 10L, 50L, false}, sink.anchors.get(0));
    assertTrue(sink.tasks.isEmpty(), "the anchor goes through recordRootAnchor only");
  }

  @Test
  void droppedEventFlagsTheAnchor() {
    LogicalTraceState state = trace(3);
    state.tryEmit();
    state.tryEmit();

    assertFalse(state.tryEmit());
    assertTrue(state.budgetExhausted());
    assertTrue(state.emitRoot(7L, "root.op", 0, 50L));
    assertArrayEquals(new Object[] {7L, "root.op", 10L, 50L, true}, sink.anchors.get(0));
  }

  @Test
  void droppedEdgeFlagsTheAnchor() {
    LogicalTraceState state = trace(2);
    state.emitEdge(1, 2, LogicalTaskSink.FORK);
    assertFalse(state.budgetExhausted(), "the first edge fits");

    state.emitEdge(1, 3, LogicalTaskSink.FORK);

    assertEquals(1, sink.edges);
    assertTrue(state.budgetExhausted());
  }

  @Test
  void refusedForkFlagsTheAnchorWithoutSpendingTheBudget() {
    LogicalTasks engine = new LogicalTasks(sink, 1.0, 2000, TTL);
    LogicalTraceState state = trace(1);

    assertNull(engine.fork(Context.root(), state));
    assertTrue(state.budgetExhausted());
    assertEquals(1, state.budget.get(), "the anchor's reserved slot is untouched");
  }

  @Test
  void childRunInlineForLackOfBudgetFlagsTheAnchor() {
    LogicalTraceState state = trace(2);
    LogicalTask recorded = LogicalTask.pendingChild(state.rootTask(), 0L);
    recorded.resolve("child");
    assertFalse(recorded.isInline());
    assertFalse(state.budgetExhausted(), "the FORK spent the last regular slot");

    LogicalTask refused = LogicalTask.pendingChild(state.rootTask(), 0L);
    refused.resolve("child");

    assertTrue(refused.isInline());
    assertTrue(state.budgetExhausted());
  }

  @Test
  void childRunInlineForTheChildCapDoesNotFlagTheAnchor() {
    LogicalTraceState state = trace(10_000);
    for (int i = 0; i <= LogicalTask.MAX_CHILDREN; i++) {
      LogicalTask.pendingChild(state.rootTask(), 0L).resolve("child");
    }

    assertFalse(state.budgetExhausted(), "the cap is not the budget");
  }

  @Test
  void refusalPastTheDeadlineIsNotBudgetExhaustion() {
    LogicalTraceState state = new LogicalTraceState(sink, LRS, System.nanoTime() - 1, 2000, 10L);

    assertFalse(state.tryEmit());
    assertFalse(state.admitsTask());
    assertFalse(state.budgetExhausted());
  }

  @Test
  void defaultSinkRecordsTheAnchorWithoutTheBudgetFlag() {
    RecordingLogicalTaskSink recording = new RecordingLogicalTaskSink();

    recording.recordRootAnchor(LRS, 7L, "root.op", 10L, 50L, true);

    assertEquals(1, recording.tasks.size());
    assertArrayEquals(
        new Object[] {
          LRS,
          7L,
          LogicalTraceState.ROOT_TASK_ID,
          "root.op",
          "",
          10L,
          10L,
          50L,
          (byte) (LogicalTaskSink.ANCHOR | LogicalTaskSink.READY_KNOWN)
        },
        recording.tasks.get(0));
  }
}
