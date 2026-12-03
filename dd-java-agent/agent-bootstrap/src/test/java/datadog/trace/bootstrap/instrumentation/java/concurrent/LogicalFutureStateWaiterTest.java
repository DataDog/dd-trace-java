package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.LogicalTraceState;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class LogicalFutureStateWaiterTest {
  private static final long LRS = 42L;
  private static final int TO_TASK = 7;
  private static final byte KIND = LogicalTaskSink.COMPLETE;

  private final List<long[]> edges = new ArrayList<>();
  private final LogicalTaskSink sink =
      new LogicalTaskSink() {
        @Override
        public long currentTicks() {
          return 1;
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
        public void recordLogicalEdge(
            long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
          edges.add(new long[] {localRootSpanId, fromTaskId, toTaskId, kind});
        }
      };

  @SuppressWarnings("unchecked")
  private final ContextStore<CompletableFuture, LogicalFutureState> store =
      mock(ContextStore.class);

  private LogicalTraceState trace() {
    LogicalTraceState trace = new LogicalTasks(sink, 1.0, 100, SECONDS.toNanos(60)).sampleRoot(LRS);
    assertNotNull(trace, "a sampled trace");
    return trace;
  }

  @Test
  void rearmedWaiterEmitsTheEdgeWhenItsFutureCompletes() {
    LogicalTraceState trace = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter waiter =
        LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);
    waiter.disarmIfPending();

    assertTrue(waiter.rearm(trace, TO_TASK, KIND), "a pending future's disarmed Waiter re-arms");
    future.complete("v");

    assertEquals(1, edges.size(), "one edge for the wait");
    assertEquals(TO_TASK, edges.get(0)[2]);
  }

  @Test
  void completionBetweenTheFiredCheckAndTheArmingLeavesTheWaiterUnarmed() {
    LogicalTraceState trace = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter waiter =
        LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);
    waiter.disarmIfPending();

    // the completer fires the disarmed Waiter after rearm saw it unfired: it reads no trace
    boolean rearmed = waiter.rearm(trace, TO_TASK, KIND, () -> future.complete("v"));

    assertTrue(edges.isEmpty(), "the completer emitted nothing: " + edges.size());
    assertFalse(rearmed, "a Waiter that missed its completion must not be handed out as armed");
    assertTrue(waiter.fired());
  }

  @Test
  void spentWaiterIsNotRearmed() {
    LogicalTraceState trace = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter waiter =
        LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);
    future.complete("v");

    assertFalse(waiter.rearm(trace, TO_TASK, KIND));
  }
}
