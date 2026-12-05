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
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;

/**
 * An edge from an external source names its completer thread only when that thread's {@code
 * complete*} call fired it: not at registration, not for a waiter that ran it, not for a completion
 * that raced the registration.
 */
class LogicalFutureStateCompleterEdgeTest {
  private static final long LRS = 42L;
  private static final int TO_TASK = 7;
  private static final byte KIND = LogicalTaskSink.COMPLETE;

  /** One recorded edge and the thread that recorded it. */
  private static final class Edge {
    final int from;
    final int to;
    final boolean byCompleter;
    final Thread thread = Thread.currentThread();

    Edge(int from, int to, boolean byCompleter) {
      this.from = from;
      this.to = to;
      this.byCompleter = byCompleter;
    }

    @Override
    public String toString() {
      return from + "->" + to + (byCompleter ? " by completer on " : " plain on ") + thread;
    }
  }

  private final List<Edge> edges = new ArrayList<>();

  // overrides the completer hook, as a sink that can name the thread does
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
        public synchronized void recordLogicalEdge(
            long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
          edges.add(new Edge(fromTaskId, toTaskId, false));
        }

        @Override
        public synchronized void recordLogicalEdgeByCompleter(
            long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
          edges.add(new Edge(fromTaskId, toTaskId, true));
        }
      };

  @SuppressWarnings("unchecked")
  private final ContextStore<CompletableFuture, LogicalFutureState> store =
      mock(ContextStore.class);

  private LogicalTraceState trace(LogicalTaskSink forSink) {
    LogicalTraceState trace =
        new LogicalTasks(forSink, 1.0, 100, SECONDS.toNanos(60)).sampleRoot(LRS);
    assertNotNull(trace, "a sampled trace");
    return trace;
  }

  private static void completeOn(String threadName, Runnable completion) throws Exception {
    Thread thread = new Thread(completion, threadName);
    thread.start();
    thread.join(SECONDS.toMillis(10));
    assertFalse(thread.isAlive());
  }

  @Test
  void externalCompletionOfAPendingInputNamesTheThreadThatCompletedIt() throws Exception {
    LogicalTraceState trace = trace(sink);
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);

    completeOn("ext-completer", () -> future.complete("v"));

    assertEquals(1, edges.size(), "one edge: " + edges);
    Edge edge = edges.get(0);
    assertEquals(0, edge.from, "from the external source");
    assertEquals(TO_TASK, edge.to);
    assertTrue(edge.byCompleter, "the completing thread is named: " + edge);
    assertEquals("ext-completer", edge.thread.getName());
  }

  @Test
  void exceptionalCompletionNamesTheCompleterToo() throws Exception {
    LogicalTraceState trace = trace(sink);
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);

    completeOn("ext-completer", () -> future.completeExceptionally(new IllegalStateException()));

    assertEquals(1, edges.size(), "one edge: " + edges);
    assertTrue(edges.get(0).byCompleter, edges.toString());
  }

  @Test
  void inputAlreadyDoneAtRegistrationHasNoCompleter() {
    LogicalTraceState trace = trace(sink);
    CompletableFuture<Object> done = CompletableFuture.completedFuture("v");

    LogicalFutureState.emitInput(store, trace, done, TO_TASK, KIND, 0, null);

    assertEquals(1, edges.size(), "one edge: " + edges);
    assertEquals(0, edges.get(0).from);
    assertFalse(edges.get(0).byCompleter, "nothing completed it later: " + edges);
  }

  @Test
  void foreignCompletionStageHasNoCompleter() {
    LogicalTraceState trace = trace(sink);

    LogicalFutureState.emitInput(store, trace, new Object(), TO_TASK, KIND, 0, null);

    assertEquals(1, edges.size(), "one edge: " + edges);
    assertFalse(edges.get(0).byCompleter, edges.toString());
  }

  @Test
  void completionByTheRegisteringThreadHasNoCompleter() {
    LogicalTraceState trace = trace(sink);
    // completes inside whenComplete, before the dependent is added: it then runs on the registrar
    CompletableFuture<Object> racing =
        new CompletableFuture<Object>() {
          @Override
          public CompletableFuture<Object> whenComplete(
              BiConsumer<? super Object, ? super Throwable> action) {
            complete("v");
            return super.whenComplete(action);
          }
        };

    LogicalFutureState.Waiter.register(store, trace, racing, TO_TASK, KIND, 0);

    assertEquals(1, edges.size(), "one edge: " + edges);
    assertEquals(0, edges.get(0).from);
    assertFalse(edges.get(0).byCompleter, "the registering thread did not complete it: " + edges);
  }

  @Test
  void completionThatRacedTheEndOfTheWaitIsEmittedByTheWaiterAndHasNoCompleter() throws Exception {
    LogicalTraceState trace = trace(sink);
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter waiter =
        LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);

    // the completer runs while the waiter's disarming decides; the waiting thread emits the edge
    waiter.disarmIfPending(
        () -> {
          try {
            completeOn("ext-completer", () -> future.complete("v"));
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        },
        () -> {});

    assertEquals(1, edges.size(), "one edge: " + edges);
    assertFalse(
        edges.get(0).byCompleter, "the edge is the waiter's, not the completer's: " + edges);
    assertEquals(Thread.currentThread(), edges.get(0).thread, "emitted by the waiting thread");
  }

  @Test
  void doneFutureFiredByAWaitingThreadHasNoCompleter() {
    LogicalTraceState trace = trace(sink);
    // reports done before its dependents ran, as a woken waiter sees a completing future
    CompletableFuture<Object> future =
        new CompletableFuture<Object>() {
          @Override
          public boolean isDone() {
            return true;
          }
        };
    LogicalFutureState.Waiter waiter =
        LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);

    waiter.fireIfDone();

    assertEquals(1, edges.size(), "one edge: " + edges);
    assertFalse(edges.get(0).byCompleter, "the firing thread is not known to be the completer");
  }

  @Test
  void sinkThatCannotNameTheCompleterStillGetsThePlainEdge() throws Exception {
    List<int[]> plain = new ArrayList<>();
    // no override of recordLogicalEdgeByCompleter: the default must fall back to the plain edge
    LogicalTaskSink legacy =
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
          public synchronized void recordLogicalEdge(
              long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
            plain.add(new int[] {fromTaskId, toTaskId, kind});
          }
        };
    LogicalTraceState trace = trace(legacy);
    CompletableFuture<Object> future = new CompletableFuture<>();
    LogicalFutureState.Waiter.register(store, trace, future, TO_TASK, KIND, 0);

    completeOn("ext-completer", () -> future.complete("v"));

    assertEquals(1, plain.size(), "the edge is not lost");
    assertEquals(0, plain.get(0)[0]);
    assertEquals(TO_TASK, plain.get(0)[1]);
  }
}
