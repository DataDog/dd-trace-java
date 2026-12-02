package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.JOIN_AND;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import completablefuture.LogicalTaskWaitAndSinkForkedTest.RecordingIntegration;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A task blocked on a promise (a future application code completes, e.g. from a gRPC callback) gets
 * its edge from the task that completes it. Forked: {@link LogicalTasks#CONFIGURED} is read once
 * per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class LogicalTaskPromiseWaitForkedTest extends AbstractInstrumentationTest {
  private static final int ROOT = 1;
  // the tracer installs the engine with its scope manager's wait hooks
  private static final RecordingIntegration PROFILING = new RecordingIntegration();

  private ExecutorService executor;

  @BeforeAll
  static void installCpaTracer() {
    tracer.close();
    writer = new ListWriter();
    CoreTracer coreTracer =
        CoreTracer.builder()
            .writer(writer)
            .idGenerationStrategy(IdGenerationStrategy.fromName("SEQUENTIAL"))
            .strictTraceWrites(true)
            .profilingContextIntegration(PROFILING)
            .build();
    TracerInstaller.forceInstallGlobalTracer(coreTracer);
    tracer = coreTracer;
  }

  @BeforeEach
  void startPool() {
    assertTrue(LogicalTasks.CONFIGURED);
    PROFILING.reset();
    AtomicInteger threads = new AtomicInteger();
    executor =
        Executors.newFixedThreadPool(
            2, r -> new Thread(r, "cpa-pool-" + threads.incrementAndGet()));
  }

  @AfterEach
  void stopPool() {
    executor.shutdownNow();
  }

  @Test
  void joinOnAPromiseGetsTheEdgeFromTheTaskThatCompletesIt() throws Exception {
    underRoot(() -> {
      CompletableFuture<String> promise = new CompletableFuture<>();
      executor.submit(completeLater(promise, 50));
      promise.join();
    });

    assertEquals(listOf(edge(ROOT, 2, FORK)), PROFILING.edgesOfKind(FORK));
    assertEquals(listOf(edge(2, ROOT, COMPLETE)), PROFILING.edgesOfKind(COMPLETE));
  }

  @Test
  void timedGetOnAPromiseGetsTheEdgeFromTheTaskThatCompletesIt() throws Exception {
    underRoot(() -> {
      CompletableFuture<String> promise = new CompletableFuture<>();
      executor.submit(completeLater(promise, 50));
      promise.get(10, SECONDS);
    });

    assertEquals(listOf(edge(2, ROOT, COMPLETE)), PROFILING.edgesOfKind(COMPLETE));
  }

  @Test
  void joinOnAllOfPromisesNamesEachCompleterOnce() throws Exception {
    underRoot(() -> {
      CompletableFuture<String> first = new CompletableFuture<>();
      CompletableFuture<String> second = new CompletableFuture<>();
      CompletableFuture<Void> both = CompletableFuture.allOf(first, second);
      executor.submit(completeLater(first, 30));
      executor.submit(completeLater(second, 60));
      both.join();
    });

    assertEquals(
        new HashSet<>(listOf(edge(2, ROOT, JOIN_AND), edge(3, ROOT, JOIN_AND))),
        new HashSet<>(PROFILING.edgesOfKind(JOIN_AND)),
        "no JOIN_AND from 0 at wake for inputs whose completers are known");
    assertEquals(2, PROFILING.edgesOfKind(JOIN_AND).size(), "each input once");
  }

  @Test
  void promiseCompletedOutsideTheTraceIsAnExternalInput() throws Exception {
    underRoot(() -> {
      CompletableFuture<String> promise = new CompletableFuture<>();
      Thread untraced = new Thread(completeLater(promise, 50), "untraced");
      // started under the root's scope but not instrumented: Thread.start captures nothing here
      untraced.start();
      promise.join();
      untraced.join();
    });

    List<List<Long>> complete = PROFILING.edgesOfKind(COMPLETE);
    assertEquals(1, complete.size(), "edges: " + PROFILING.edges());
    assertEquals(ROOT, complete.get(0).get(1).intValue());
  }

  @Test
  void joinOnAFutureWithAKnownProducerStillGetsOneEdgeAtWake() throws Exception {
    underRoot(() ->
        CompletableFuture.supplyAsync(
                () -> {
                  sleep(50);
                  return "v";
                },
                executor)
            .join());

    assertEquals(listOf(edge(2, ROOT, COMPLETE)), PROFILING.edgesOfKind(COMPLETE));
  }

  private void underRoot(Body body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      body.run();
    }
    PROFILING.awaitSegmentsQuiet();
    root.finish();
  }

  interface Body {
    void run() throws Exception;
  }

  private static Runnable completeLater(CompletableFuture<String> promise, long millis) {
    return () -> {
      sleep(millis);
      promise.complete("v");
    };
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static List<Long> edge(int from, int to, byte kind) {
    List<Long> edge = new ArrayList<>();
    edge.add((long) from);
    edge.add((long) to);
    edge.add((long) kind);
    return edge;
  }

  @SafeVarargs
  private static <T> List<T> listOf(T... items) {
    List<T> out = new ArrayList<>();
    for (T item : items) {
      out.add(item);
    }
    return out;
  }
}
