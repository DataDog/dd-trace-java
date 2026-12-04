package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A dependent stage of a pending future gets one edge from the task that completes the source,
 * stamped before the dependent is dispatched or run. The JDK runs the dependents of a source that
 * completes as a dependent of another future (a {@code whenComplete} wrapper, as the JDK HttpClient
 * makes) after the callbacks registered earlier, so the edge cannot wait for its own registration
 * to fire. Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class LogicalTaskSourceCompletionEdgeForkedTest extends AbstractInstrumentationTest {
  private final TimedSink sink = new TimedSink();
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
  void asyncDependentOfAPromiseGetsTheEdgeFromItsCompleterBeforeTheDispatch() throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();
    AtomicLong dispatched = new AtomicLong();
    Executor recording = recordingExecutor(dispatched);

    underRoot(() -> {
      CompletableFuture<?> stage = promise.thenApplyAsync(String::length, recording);
      completeLater(promise);
      return stage;
    });

    // tasks: 2 the dependent, 3 the runnable that completes the promise
    assertOneEdgeBefore(2, 3, dispatched.get());
  }

  @Test
  void asyncDependentOfANestedSourceGetsTheEdgeFromItsCompleterBeforeTheDispatch()
      throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();
    CompletableFuture<String> source = untraced(() -> promise.whenComplete((value, error) -> {}));
    AtomicLong dispatched = new AtomicLong();
    Executor recording = recordingExecutor(dispatched);

    underRoot(() -> {
      CompletableFuture<?> stage = source.thenApplyAsync(String::length, recording);
      completeLater(promise);
      return stage;
    });

    assertOneEdgeBefore(2, 3, dispatched.get());
  }

  @Test
  void inlineDependentOfANestedSourceGetsTheEdgeFromItsCompleterBeforeItRuns() throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();
    CompletableFuture<String> source = untraced(() -> promise.whenComplete((value, error) -> {}));
    AtomicLong started = new AtomicLong();

    underRoot(() -> {
      CompletableFuture<?> stage =
          source.thenApply(value -> {
            started.set(System.nanoTime());
            return value.length();
          });
      completeLater(promise);
      return stage;
    });

    assertOneEdgeBefore(2, 3, started.get());
  }

  @Test
  void everyDependentOfANestedSourceGetsItsOwnEdgeBeforeItRuns() throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();
    CompletableFuture<String> source = untraced(() -> promise.whenComplete((value, error) -> {}));
    AtomicLong firstStarted = new AtomicLong();
    AtomicLong secondStarted = new AtomicLong();

    underRoot(() -> {
      CompletableFuture<Integer> first =
          source.thenApply(value -> {
            firstStarted.set(System.nanoTime());
            return value.length();
          });
      CompletableFuture<Integer> second =
          source.thenApply(value -> {
            secondStarted.set(System.nanoTime());
            return value.length();
          });
      completeLater(promise);
      return CompletableFuture.allOf(first, second);
    });

    // tasks: 2 first, 3 second, 4 the runnable that completes the promise
    assertOneEdgeBefore(2, 4, firstStarted.get());
    assertOneEdgeBefore(3, 4, secondStarted.get());
  }

  @Test
  void dependentOfANestedSourceCompletedByAnotherTraceGetsTheEdgeFromTheExternalTask()
      throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();
    CompletableFuture<String> source = untraced(() -> promise.whenComplete((value, error) -> {}));
    AtomicLong started = new AtomicLong();

    underRoot(() -> {
      CompletableFuture<?> stage =
          source.thenApply(value -> {
            started.set(System.nanoTime());
            return value.length();
          });
      CompletableFuture.runAsync(
          () -> {
            // a task of another trace completes it: its id means nothing in this trace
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

    assertOneEdgeBefore(2, 0, started.get());
  }

  @Test
  void dependentRunInlineByItsCompleterHasOneEdge() throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();

    underRoot(() -> {
      CompletableFuture<?> stage = promise.thenApply(String::length);
      completeLater(promise);
      return stage;
    });

    assertEquals(1, sink.edgesInto(2, COMPLETE).size(), "one edge: " + sink.edgesInto(2, COMPLETE));
    assertEquals(3, sink.edgesInto(2, COMPLETE).get(0).from);
  }

  @Test
  void dependentOfANestedSourceRunInlineByItsCompleterHasOneEdge() throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();
    CompletableFuture<String> source = untraced(() -> promise.whenComplete((value, error) -> {}));

    underRoot(() -> {
      CompletableFuture<?> stage = source.thenApply(String::length);
      completeLater(promise);
      return stage;
    });

    assertEquals(1, sink.edgesInto(2, COMPLETE).size(), "one edge: " + sink.edgesInto(2, COMPLETE));
    assertEquals(3, sink.edgesInto(2, COMPLETE).get(0).from);
  }

  @Test
  void dependentOfACompletedSourceHasOneEdgeFromTheExternalTask() throws Exception {
    CompletableFuture<String> done = untraced(() -> CompletableFuture.completedFuture("v"));

    underRoot(() -> done.thenApplyAsync(String::length, pool));

    assertEquals(1, sink.edgesInto(2, COMPLETE).size(), "one edge: " + sink.edgesInto(2, COMPLETE));
    assertEquals(0, sink.edgesInto(2, COMPLETE).get(0).from);
  }

  @Test
  void unsampledTraceGetsNoEdge() throws Exception {
    LogicalTasks.uninstall((LogicalTasks) engine);
    install(0.0);
    CompletableFuture<String> promise = new CompletableFuture<>();
    CompletableFuture<String> source = untraced(() -> promise.whenComplete((value, error) -> {}));

    underRoot(() -> {
      CompletableFuture<?> stage = source.thenApplyAsync(String::length, pool);
      completeLater(promise);
      return stage;
    });

    assertEquals(0, sink.edgeCount(), "an unsampled trace records no edge: " + sink.edgeCount());
  }

  private void assertOneEdgeBefore(int to, int from, long before) {
    List<TimedEdge> edges = sink.edgesInto(to, COMPLETE);
    assertEquals(1, edges.size(), "one COMPLETE edge into task " + to + ": " + edges);
    assertEquals(from, edges.get(0).from, "from the completer: " + edges);
    assertTrue(before != 0, "the dependent was dispatched or run");
    assertTrue(
        edges.get(0).nanos < before,
        "the edge is stamped at the source's completion, before the dependent is dispatched or"
            + " run: edge "
            + edges.get(0).nanos
            + " dependent "
            + before);
  }

  private Executor recordingExecutor(AtomicLong dispatched) {
    return task -> {
      dispatched.compareAndSet(0, System.nanoTime());
      pool.execute(task);
    };
  }

  private void completeLater(CompletableFuture<String> promise) {
    CompletableFuture.runAsync(() -> promise.complete("v"), completers);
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

  static final class TimedEdge {
    final int from;
    final int to;
    final byte kind;
    final long nanos;

    TimedEdge(int from, int to, byte kind, long nanos) {
      this.from = from;
      this.to = to;
      this.kind = kind;
      this.nanos = nanos;
    }

    @Override
    public String toString() {
      return from + "->" + to + " kind " + kind + " at " + nanos;
    }
  }

  /** Records the edges with the {@link System#nanoTime} at which they arrived. */
  static final class TimedSink implements LogicalTaskSink {
    private final AtomicLong ticks = new AtomicLong();
    private final List<TimedEdge> edges = new ArrayList<>();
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
      edges.add(new TimedEdge(fromTaskId, toTaskId, kind, System.nanoTime()));
      lastEventNanos = System.nanoTime();
    }

    synchronized List<TimedEdge> edgesInto(int to, byte kind) {
      List<TimedEdge> matching = new ArrayList<>();
      for (TimedEdge edge : edges) {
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
