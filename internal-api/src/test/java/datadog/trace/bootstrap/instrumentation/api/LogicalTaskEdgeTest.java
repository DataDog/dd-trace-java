package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LogicalTaskEdgeTest {
  private static final long TTL = SECONDS.toNanos(60);
  private static final long LRS = 42L;

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();

  private LogicalTraceState trace(int budget) {
    return new LogicalTraceState(sink, LRS, System.nanoTime() + TTL, budget, 10L);
  }

  @Test
  void selfEdgeIsDroppedWithoutSpendingTheBudget() {
    LogicalTraceState state = trace(3);

    state.emitEdge(5, 5, LogicalTaskSink.COMPLETE);
    state.emitEdge(5, 5, LogicalTaskSink.JOIN_AND);

    assertTrue(sink.edges.isEmpty());
    assertEquals(3, state.budget.get());
    assertFalse(state.budgetExhausted());
  }

  @Test
  void joinOrSelfEdgeIsKept() {
    LogicalTraceState state = trace(3);

    state.emitEdge(5, 5, LogicalTaskSink.JOIN_OR);

    assertEquals(1, sink.edges.size());
    assertArrayEquals(new long[] {LRS, 5, 5, LogicalTaskSink.JOIN_OR}, sink.edges.get(0));
    assertEquals(2, state.budget.get(), "it spends the budget like any other edge");
  }

  @Test
  void edgesBetweenTwoTasksAndExternalInputsAreStillEmitted() {
    LogicalTraceState state = trace(2000);

    state.emitEdge(2, 5, LogicalTaskSink.COMPLETE);
    state.emitEdge(0, 5, LogicalTaskSink.JOIN_AND);

    assertEquals(2, sink.edges.size());
    assertArrayEquals(new long[] {LRS, 2, 5, LogicalTaskSink.COMPLETE}, sink.edges.get(0));
    assertArrayEquals(new long[] {LRS, 0, 5, LogicalTaskSink.JOIN_AND}, sink.edges.get(1));
  }

  @Test
  void summaryMemberCompletingItsParentEmitsAnEdgeButNotIntoAnotherMember() {
    LogicalTraceState state = trace(10_000);
    LogicalTask parent = LogicalTask.pendingChild(state.rootTask(), 0L);
    parent.resolve("parent");
    for (int i = 0; i < LogicalTask.MAX_CHILDREN; i++) {
      LogicalTask.pendingChild(parent, 0L).resolve("child");
    }
    LogicalTask overCap = LogicalTask.pendingChild(parent, 0L);
    LogicalTask other = LogicalTask.pendingChild(parent, 0L);
    overCap.resolve("child");
    other.resolve("child");
    assertFalse(overCap.isInline());
    assertNotEquals(parent.id(), overCap.id(), "a member reports its summary's id");
    int edgesBefore = sink.edges.size();

    state.emitEdge(overCap.id(), parent.id(), LogicalTaskSink.COMPLETE);
    state.emitEdge(overCap.id(), other.id(), LogicalTaskSink.COMPLETE);

    assertEquals(edgesBefore + 1, sink.edges.size(), "the second edge links the summary to itself");
    assertEquals(overCap.id(), sink.edges.get(edgesBefore)[1]);
    assertEquals(parent.id(), sink.edges.get(edgesBefore)[2]);
  }
}
