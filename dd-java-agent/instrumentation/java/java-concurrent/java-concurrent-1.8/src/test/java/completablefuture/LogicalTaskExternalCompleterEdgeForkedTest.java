package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The edge into a stage whose input an uninstrumented library completes from its own thread names
 * that thread; every other edge from an external source does not. Forked: {@link
 * LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class LogicalTaskExternalCompleterEdgeForkedTest extends AbstractInstrumentationTest {
  private final CompleterSink sink = new CompleterSink();
  // typed Object: test class signatures must not name bootstrap classes
  private Object engine;
  private ExecutorService completers;
  private ExecutorService pool;

  @BeforeEach
  void installEngine() {
    assertTrue(LogicalTasks.CONFIGURED);
    install(1.0);
    completers = Executors.newFixedThreadPool(2, r -> new Thread(r, "completer-pool"));
    pool = Executors.newFixedThreadPool(2, r -> new Thread(r, "dependent-pool"));
  }

  @AfterEach
  void uninstallEngine() {
    LogicalTasks.uninstall((LogicalTasks) engine);
    completers.shutdownNow();
    pool.shutdownNow();
  }

  private void install(double sampleRate) {
    LogicalTasks installed = new LogicalTasks(sink, sampleRate, 2000, SECONDS.toNanos(60));
    LogicalTasks.install(installed);
    engine = installed;
  }

  @Test
  void libraryThreadCompletingAPromiseIsNamedOnTheEdgeIntoTheStage() throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();
    CountdownGate registered = new CountdownGate();

    Thread library =
        startLibraryThread(
            "ext-lib-poller",
            () -> {
              registered.await();
              promise.complete("v");
            });
    underRoot(() -> {
      CompletableFuture<?> stage = promise.thenApplyAsync(String::length, pool);
      registered.open();
      return stage;
    });
    library.join(SECONDS.toMillis(10));

    // task 2 is the dependent stage
    List<SeenEdge> edges = sink.edgesInto(2, COMPLETE);
    assertEquals(1, edges.size(), "one COMPLETE edge into the stage: " + edges);
    assertEquals(0, edges.get(0).from, "from the external source: " + edges);
    assertTrue(edges.get(0).byCompleter, "the library thread is named: " + edges);
    assertEquals("ext-lib-poller", edges.get(0).thread, edges.toString());
  }

  @Test
  void completionByATaskOfTheSameTraceHasNoCompleterThread() throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();

    underRoot(() -> {
      CompletableFuture<?> stage = promise.thenApplyAsync(String::length, pool);
      CompletableFuture.runAsync(() -> promise.complete("v"), completers);
      return stage;
    });

    // tasks: 2 the dependent stage, 3 the runnable that completes the promise
    List<SeenEdge> edges = sink.edgesInto(2, COMPLETE);
    assertEquals(1, edges.size(), "one COMPLETE edge into the stage: " + edges);
    assertEquals(3, edges.get(0).from, "the task identifies the completer: " + edges);
    assertFalse(edges.get(0).byCompleter, "a task of the trace needs no thread: " + edges);
  }

  @Test
  void completionByATaskOfAnotherTraceNamesItsThread() throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();

    underRoot(() -> {
      CompletableFuture<?> stage = promise.thenApplyAsync(String::length, pool);
      CompletableFuture.runAsync(
          () -> {
            try (ContextScope noParent = Context.root().attach()) {
              AgentSpan other = startSpan("test", "other.root");
              try (ContextScope ignored = activateSpan(other)) {
                promise.complete("v");
              }
              other.finish();
            }
          },
          completers);
      return stage;
    });

    List<SeenEdge> edges = sink.edgesInto(2, COMPLETE);
    assertEquals(1, edges.size(), "one COMPLETE edge into the stage: " + edges);
    assertEquals(0, edges.get(0).from, "a task id of another trace means nothing here: " + edges);
    assertTrue(edges.get(0).byCompleter, "its thread is named, for cross-request typing: " + edges);
    assertEquals("completer-pool", edges.get(0).thread);
  }

  @Test
  void sourceAlreadyCompletedWhenTheStageIsBuiltHasNoCompleterThread() throws Exception {
    CompletableFuture<String> done = untraced(() -> CompletableFuture.completedFuture("v"));

    underRoot(() -> done.thenApplyAsync(String::length, pool));

    List<SeenEdge> edges = sink.edgesInto(2, COMPLETE);
    assertEquals(1, edges.size(), "one COMPLETE edge into the stage: " + edges);
    assertEquals(0, edges.get(0).from);
    assertFalse(edges.get(0).byCompleter, "no thread completed it afterwards: " + edges);
  }

  @Test
  void unsampledTraceRecordsNoEdgeAtAll() throws Exception {
    LogicalTasks.uninstall((LogicalTasks) engine);
    install(0.0);
    CompletableFuture<String> promise = new CompletableFuture<>();
    CountdownGate registered = new CountdownGate();

    Thread library =
        startLibraryThread(
            "ext-lib-poller",
            () -> {
              registered.await();
              promise.complete("v");
            });
    underRoot(() -> {
      CompletableFuture<?> stage = promise.thenApplyAsync(String::length, pool);
      registered.open();
      return stage;
    });
    library.join(SECONDS.toMillis(10));

    assertEquals(0, sink.edgeCount(), "an unsampled trace records no edge: " + sink.edgeCount());
  }

  /** Starts a thread of no trace, as a client library's own poller thread is. */
  private static Thread startLibraryThread(String name, Runnable body) throws Exception {
    AtomicReference<Thread> started = new AtomicReference<>();
    Thread parent =
        new Thread(() -> {
          try (ContextScope ignored = Context.root().attach()) {
            Thread child = new Thread(body, name);
            child.start();
            started.set(child);
          }
        });
    parent.start();
    parent.join(SECONDS.toMillis(10));
    return started.get();
  }

  /** Runs {@code body} on a thread of no trace: the futures it makes carry no CPA state. */
  private static <T> T untraced(Supplier<T> body) throws Exception {
    AtomicReference<T> result = new AtomicReference<>();
    Thread thread =
        new Thread(() -> {
          try (ContextScope ignored = Context.root().attach()) {
            result.set(body.get());
          }
        });
    thread.start();
    thread.join(SECONDS.toMillis(10));
    return result.get();
  }

  private void underRoot(Supplier<CompletableFuture<?>> body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    CompletableFuture<?> result;
    try (ContextScope ignored = activateSpan(root)) {
      result = body.get();
    }
    result.get(10, SECONDS);
    // segments are emitted when the worker scope closes, which can trail the future's completion
    sink.awaitQuiet();
    root.finish();
  }

  /** Lets the library thread wait until the stage is registered. */
  private static final class CountdownGate {
    private final java.util.concurrent.CountDownLatch latch =
        new java.util.concurrent.CountDownLatch(1);

    void open() {
      latch.countDown();
    }

    void await() {
      try {
        assertTrue(latch.await(10, SECONDS), "the stage was not registered in time");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
    }
  }

  static final class SeenEdge {
    final int from;
    final int to;
    final byte kind;
    final boolean byCompleter;
    final String thread;

    SeenEdge(int from, int to, byte kind, boolean byCompleter, String thread) {
      this.from = from;
      this.to = to;
      this.kind = kind;
      this.byCompleter = byCompleter;
      this.thread = thread;
    }

    @Override
    public String toString() {
      return from
          + "->"
          + to
          + " kind "
          + kind
          + (byCompleter ? " by completer " : " plain ")
          + thread;
    }
  }

  /** Records the edges with the thread that wrote them and whether it named a completer. */
  static final class CompleterSink implements LogicalTaskSink {
    private final AtomicLong ticks = new AtomicLong();
    private final List<SeenEdge> edges = new ArrayList<>();
    private volatile long lastEventNanos;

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
        byte flags) {
      lastEventNanos = System.nanoTime();
    }

    @Override
    public synchronized void recordLogicalEdge(
        long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
      edges.add(new SeenEdge(fromTaskId, toTaskId, kind, false, Thread.currentThread().getName()));
      lastEventNanos = System.nanoTime();
    }

    @Override
    public synchronized void recordLogicalEdgeByCompleter(
        long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
      edges.add(new SeenEdge(fromTaskId, toTaskId, kind, true, Thread.currentThread().getName()));
      lastEventNanos = System.nanoTime();
    }

    synchronized List<SeenEdge> edgesInto(int to, byte kind) {
      List<SeenEdge> matching = new ArrayList<>();
      for (SeenEdge edge : edges) {
        if (edge.to == to && edge.kind == kind) {
          matching.add(edge);
        }
      }
      return matching;
    }

    synchronized int edgeCount() {
      return edges.size();
    }

    void awaitQuiet() throws InterruptedException {
      Thread.sleep(100);
      long deadline = System.nanoTime() + SECONDS.toNanos(5);
      while (System.nanoTime() < deadline
          && System.nanoTime() - lastEventNanos < SECONDS.toNanos(1) / 5) {
        Thread.sleep(20);
      }
    }
  }
}
