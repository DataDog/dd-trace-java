package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.LogicalTraceState;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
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

  private final Map<Object, LogicalFutureState> states = new HashMap<>();

  // keeps the state per future, as the instrumentation's store does
  @SuppressWarnings("unchecked")
  private final ContextStore<CompletableFuture, LogicalFutureState> mapStore =
      new ContextStore<CompletableFuture, LogicalFutureState>() {
        @Override
        public LogicalFutureState get(CompletableFuture key) {
          return states.get(key);
        }

        @Override
        public void put(CompletableFuture key, LogicalFutureState context) {
          states.put(key, context);
        }

        @Override
        public LogicalFutureState getOrPut(CompletableFuture key, LogicalFutureState context) {
          return states.computeIfAbsent(key, k -> context);
        }

        @Override
        public LogicalFutureState getOrCompute(
            CompletableFuture key, Function<? super CompletableFuture, LogicalFutureState> f) {
          return states.computeIfAbsent(key, k -> f.apply(key));
        }

        @Override
        public LogicalFutureState remove(CompletableFuture key) {
          return states.remove(key);
        }
      };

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
  void completionAfterTheTraceWriteLeavesTheWaiterUnarmedAndEmitsNoEdge() {
    LogicalTraceState trace = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter waiter =
        LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);
    waiter.disarmIfPending();

    // the completer fires the disarmed Waiter after rearm wrote the trace: the caller's replacement
    // Waiter emits the wait's edge, so this one must not as well
    boolean rearmed = waiter.rearm(trace, TO_TASK, KIND, () -> future.complete("v"));

    assertTrue(edges.isEmpty(), "the completer emitted nothing: " + edges);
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

  @Test
  void completionAfterThePendingCheckOfAnEndedWaitEmitsNoEdge() {
    LogicalTraceState trace = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter waiter =
        LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);

    // the wait timed out on a pending future; the completion comes before the disarming commits
    waiter.disarmIfPending(() -> {}, () -> future.complete("v"));

    assertTrue(edges.isEmpty(), "an edge into a wait that had ended: " + edges);
    assertTrue(waiter.fired());
    assertFalse(waiter.rearm(trace, TO_TASK, KIND), "spent");
  }

  @Test
  void completionThatEndedTheWaitKeepsItsEdgeWhenItRunsDuringTheDisarming() {
    LogicalTraceState trace = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter waiter =
        LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);

    // the future completes after the wait ended its arming but before the pending check
    waiter.disarmIfPending(() -> future.complete("v"), () -> {});

    assertEquals(1, edges.size(), "the completion woke the wait: " + edges);
    assertEquals(TO_TASK, edges.get(0)[2]);
    assertTrue(waiter.fired());
  }

  @Test
  void doneFutureWhoseCompletionHasNotRunYetEmitsItsEdgeOnce() {
    LogicalTraceState trace = trace();
    // reports done before its dependents ran, as a woken waiter sees a completing future
    CompletableFuture<Object> future =
        new CompletableFuture<Object>() {
          @Override
          public boolean isDone() {
            return true;
          }
        };
    LogicalFutureState.Waiter waiter = armedWaiterOn(trace, future);

    waiter.disarmIfPending();
    assertTrue(edges.isEmpty(), "the completer has not run: " + edges);
    assertFalse(waiter.fired());
    future.complete("v");

    assertEquals(1, edges.size(), "exactly one edge: " + edges);
    assertTrue(waiter.fired());
  }

  @Test
  void pendingFutureDisarmsAndLaterCompletionEmitsNothing() {
    LogicalTraceState trace = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter waiter =
        LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);

    waiter.disarmIfPending();
    future.complete("v");

    assertTrue(edges.isEmpty(), "the wait had ended: " + edges);
    assertTrue(waiter.fired());
  }

  @Test
  void waiterArmedByAnotherTraceIsNotHandedToThisOne() {
    LogicalTraceState first = trace();
    LogicalTraceState second = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter waiter =
        LogicalFutureState.Waiter.register(store, first, future, TO_TASK, KIND, 0);

    assertFalse(waiter.rearm(second, TO_TASK, KIND), "still armed for the first trace");
    assertTrue(waiter.rearm(first, TO_TASK, KIND), "the armed trace keeps it");
    assertFalse(waiter.rearm(first, TO_TASK + 1, KIND), "another task's wait");
    assertFalse(waiter.rearm(first, TO_TASK, LogicalTaskSink.JOIN_AND), "another kind");
  }

  @Test
  void completerNamedAtCompletionEntryIsTheSourceOfTheEdge() {
    LogicalTraceState trace = trace();
    LogicalTask completer = trace.rootTask();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.watch(mapStore, trace, future, TO_TASK, KIND, 0);
    LogicalFutureState state = mapStore.get(future);

    state.nameCompleter(completer);
    future.complete("v");

    assertEquals(1, edges.size(), "one edge for the wait: " + edges);
    assertEquals(completer.id(), edges.get(0)[1], "from the named completer");
    assertEquals(TO_TASK, edges.get(0)[2]);
    assertNull(state.namedCompleter(), "consumed: a spent name must not outlive the edge");
  }

  @Test
  void firstCompleterNamedWins() {
    LogicalTraceState trace = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.watch(mapStore, trace, future, TO_TASK, KIND, 0);
    LogicalFutureState state = mapStore.get(future);

    state.nameCompleter(trace.rootTask());
    state.nameCompleter(trace.rootInlineView());

    assertEquals(trace.rootTask(), state.namedCompleter());
  }

  @Test
  void completerNamedWhileNoWaiterAwaitsIsIgnored() {
    LogicalTraceState trace = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter waiter =
        LogicalFutureState.watch(mapStore, trace, future, TO_TASK, KIND, 0);
    waiter.disarmIfPending();
    LogicalFutureState state = mapStore.get(future);

    state.nameCompleter(trace.rootTask());
    assertNull(state.namedCompleter(), "the wait had ended: nobody awaits this completion");
    LogicalFutureState.watch(mapStore, trace, future, TO_TASK, KIND, 0);
    future.complete("v");

    assertEquals(1, edges.size(), "edges: " + edges);
    assertEquals(0, edges.get(0)[1], "no completer named for the new wait: an external input");
  }

  @Test
  void completerNamedByTheEndingWindowOfAPendingWaitIsForgotten() {
    LogicalTraceState trace = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter waiter =
        LogicalFutureState.watch(mapStore, trace, future, TO_TASK, KIND, 0);
    LogicalFutureState state = mapStore.get(future);

    // a completion entered while the wait ended; the future is still pending at the check
    waiter.disarmIfPending(() -> state.nameCompleter(trace.rootTask()), () -> {});
    assertNull(state.namedCompleter(), "the name belongs to a completion the wait did not see");
    LogicalFutureState.watch(mapStore, trace, future, TO_TASK, KIND, 0);
    future.complete("v");

    assertEquals(1, edges.size(), "edges: " + edges);
    assertEquals(0, edges.get(0)[1], "an external input, not the forgotten name");
  }

  @Test
  void waitingTaskNamedAsCompleterIsAnUnknownCompleter() {
    LogicalTraceState trace = trace();
    LogicalTask waiting = trace.rootTask();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.watch(mapStore, trace, future, waiting.id(), KIND, 0);

    // the woken waiting task enters the completion path before the completer names itself
    mapStore.get(future).nameCompleter(waiting);
    future.complete("v");

    assertEquals(1, edges.size(), "a self edge is dropped, not the wait's only edge: " + edges);
    assertEquals(0, edges.get(0)[1], "an external input");
    assertEquals(waiting.id(), edges.get(0)[2]);
  }

  @Test
  void completionEnteredOnAnAlreadyDoneFutureNamesNoCompleter() {
    LogicalTraceState trace = trace();
    // done before its dependents ran, so a late complete() on it completes nothing
    CompletableFuture<Object> future =
        new CompletableFuture<Object>() {
          @Override
          public boolean isDone() {
            return true;
          }
        };
    LogicalFutureState.watch(mapStore, trace, future, TO_TASK, KIND, 0);
    LogicalFutureState state = mapStore.get(future);

    state.nameCompleter(trace.rootTask());
    assertNull(state.namedCompleter(), "a task entering a late complete() did not complete it");
    future.complete("v");

    assertEquals(1, edges.size(), "edges: " + edges);
    assertEquals(0, edges.get(0)[1], "an external input, not the late completer");
  }

  @Test
  void severalWaitersOnOnePromiseEachGetTheNamedCompleter() {
    LogicalTraceState trace = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.watch(mapStore, trace, future, TO_TASK, KIND, 0);
    LogicalFutureState.watch(mapStore, trace, future, TO_TASK + 1, KIND, 0);

    mapStore.get(future).nameCompleter(trace.rootTask());
    future.complete("v");

    assertEquals(2, edges.size(), "one edge per waiting task: " + edges);
    for (long[] edge : edges) {
      assertEquals(LogicalTraceState.ROOT_TASK_ID, edge[1], "from the named completer: " + edges);
    }
    assertNull(mapStore.get(future).namedCompleter(), "consumed once every Waiter emitted");
  }

  @Test
  void nameSurvivesAWaiterThatDisarmedWhileAnotherStillAwaits() {
    LogicalTraceState trace = trace();
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter ended =
        LogicalFutureState.watch(mapStore, trace, future, TO_TASK, KIND, 0);
    LogicalFutureState.watch(mapStore, trace, future, TO_TASK + 1, KIND, 0);
    LogicalFutureState state = mapStore.get(future);

    state.nameCompleter(trace.rootTask());
    ended.disarmIfPending(); // the first wait timed out; the second still awaits the completion
    assertEquals(trace.rootTask(), state.namedCompleter(), "the second wait still needs it");
    future.complete("v");

    assertEquals(1, edges.size(), "only the wait that still awaited: " + edges);
    assertEquals(TO_TASK + 1, edges.get(0)[2]);
    assertEquals(LogicalTraceState.ROOT_TASK_ID, edges.get(0)[1], "from the named completer");
    assertNull(state.namedCompleter(), "consumed by the last Waiter");
  }

  /** A Waiter armed on {@code future} that registered nothing, so only the test completes it. */
  private LogicalFutureState.Waiter armedWaiterOn(
      LogicalTraceState trace, CompletableFuture<Object> future) {
    return LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);
  }
}
