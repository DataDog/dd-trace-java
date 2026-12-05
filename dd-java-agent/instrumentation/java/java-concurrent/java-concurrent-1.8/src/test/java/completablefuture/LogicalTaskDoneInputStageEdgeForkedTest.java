// Copyright 2026 Datadog, Inc.
package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.JOIN_AND;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import completablefuture.CompletableFutureLogicalTaskForkedTest.RecordingSink;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Stages and joins over inputs that are done, and over inputs produced by a task of the trace: a
 * thread that runs a sampled task keeps every edge, and a thread that runs none records nothing.
 * Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class LogicalTaskDoneInputStageEdgeForkedTest extends AbstractInstrumentationTest {
  private final RecordingSink sink = new RecordingSink();
  // typed Object: test class signatures must not name bootstrap classes
  private Object engine;
  private ExecutorService executor;

  @BeforeEach
  void installEngine() {
    assertTrue(LogicalTasks.CONFIGURED);
    LogicalTasks installed = new LogicalTasks(sink, 1.0, 2000, SECONDS.toNanos(60));
    LogicalTasks.install(installed);
    engine = installed;
    executor = Executors.newFixedThreadPool(3, r -> new Thread(r, "done-input-pool"));
  }

  @AfterEach
  void uninstallEngine() {
    LogicalTasks.uninstall((LogicalTasks) engine);
    executor.shutdownNow();
  }

  @Test
  void asyncStageOnAProducedDoneInputGetsTheCompleteEdgeFromItsProducer() throws Exception {
    underRoot(() -> {
      CompletableFuture<String> produced = producedDone("v");
      return produced.thenApplyAsync(String::length, executor);
    });

    // tasks: 2 the producer, 3 the stage
    assertEquals(Arrays.asList(edge(1, 2, FORK), edge(1, 3, FORK)), sink.edgesOfKind(FORK));
    assertEquals(Arrays.asList(edge(2, 3, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  @Test
  void asyncBothStageOnTwoProducedDoneInputsJoinsBothProducers() throws Exception {
    underRoot(() -> {
      CompletableFuture<String> left = producedDone("l");
      CompletableFuture<String> right = producedDone("r");
      return left.thenCombineAsync(right, String::concat, executor);
    });

    // tasks: 2 and 3 the producers, 4 the stage
    assertEquals(
        Arrays.asList(edge(1, 2, FORK), edge(1, 3, FORK), edge(1, 4, FORK)),
        sink.edgesOfKind(FORK));
    assertEquals(
        Arrays.asList(edge(2, 4, JOIN_AND), edge(3, 4, JOIN_AND)), sink.edgesOfKind(JOIN_AND));
  }

  @Test
  void allOfOverProducedDoneInputsJoinsEveryProducerIntoItsDependent() throws Exception {
    underRoot(() -> {
      CompletableFuture<?>[] inputs = {producedDone("a"), producedDone("b")};
      return CompletableFuture.allOf(inputs).thenApplyAsync(ignored -> "done", executor);
    });

    // tasks: 2 and 3 the producers, 4 the stage; the done relays are not tasks
    assertEquals(
        Arrays.asList(edge(1, 2, FORK), edge(1, 3, FORK), edge(1, 4, FORK)),
        sink.edgesOfKind(FORK));
    assertEquals(
        Arrays.asList(edge(2, 4, JOIN_AND), edge(3, 4, JOIN_AND)), sink.edgesOfKind(JOIN_AND));
    assertTrue(sink.edgesOfKind(COMPLETE).isEmpty());
  }

  @Test
  void nonAsyncStageOnAProducedDoneInputRunsInlineAsNoTask() throws Exception {
    underRoot(() -> {
      CompletableFuture<String> produced = producedDone("v");
      CompletableFuture<Integer> inline = produced.thenApply(String::length);
      assertTrue(inline.isDone(), "the stage ran in the caller");
      return inline;
    });

    assertEquals(Arrays.asList(edge(1, 2, FORK)), sink.edgesOfKind(FORK));
    assertTrue(sink.edgesOfKind(COMPLETE).isEmpty());
    assertEquals(setOf(2), sink.segmentTaskIds());
  }

  @Test
  void nonAsyncBothStageOnTwoProducedDoneInputsRunsInlineAsNoTask() throws Exception {
    underRoot(() -> {
      CompletableFuture<String> left = producedDone("l");
      CompletableFuture<String> right = producedDone("r");
      CompletableFuture<String> inline = left.thenCombine(right, String::concat);
      assertTrue(inline.isDone(), "the stage ran in the caller");
      return inline;
    });

    assertEquals(Arrays.asList(edge(1, 2, FORK), edge(1, 3, FORK)), sink.edgesOfKind(FORK));
    assertTrue(sink.edgesOfKind(JOIN_AND).isEmpty());
    assertEquals(setOf(2, 3), sink.segmentTaskIds());
  }

  @Test
  void aThreadOutsideTheTraceRecordsNoEdgeForAnyStageOrJoin() throws Exception {
    // a live sampled trace keeps the hooks armed, but this thread runs none of its tasks
    AgentSpan root = startSpan("test", "root.op");
    try {
      CompletableFuture<String> done = CompletableFuture.completedFuture("v");
      CompletableFuture<String> pending = new CompletableFuture<>();
      List<CompletableFuture<?>> stages = new ArrayList<>();
      stages.add(done.thenApply(String::length));
      stages.add(done.thenCombine(done, String::concat));
      stages.add(done.thenApplyAsync(String::length, executor));
      stages.add(done.thenCombineAsync(done, String::concat, executor));
      stages.add(CompletableFuture.allOf(done, done));
      stages.add(CompletableFuture.anyOf(done, pending));
      stages.add(pending.thenApply(String::length));
      stages.add(pending.thenCombine(done, String::concat));
      pending.complete("v");
      for (CompletableFuture<?> stage : stages) {
        stage.get(10, SECONDS);
      }
      sink.awaitSegmentsQuiet();
    } finally {
      root.finish();
    }

    assertTrue(sink.edges.isEmpty(), "no edge from a thread that runs no sampled task");
    assertTrue(sink.segmentTaskIds().isEmpty());
  }

  /** A future that task 2, 3... of the trace completed, and that is done when this returns. */
  private CompletableFuture<String> producedDone(String value) throws Exception {
    CompletableFuture<String> produced = CompletableFuture.supplyAsync(() -> value, executor);
    long deadline = System.nanoTime() + SECONDS.toNanos(10);
    while (!produced.isDone() && System.nanoTime() < deadline) {
      Thread.yield();
    }
    assertTrue(produced.isDone(), "the producer finished before its consumer");
    return produced;
  }

  private void underRoot(Body body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    CompletableFuture<?> result;
    try (ContextScope ignored = activateSpan(root)) {
      result = body.run();
    }
    result.get(10, SECONDS);
    // segments are emitted when the worker scope closes, which can trail the future's completion
    sink.awaitSegmentsQuiet();
    root.finish();
  }

  interface Body {
    CompletableFuture<?> run() throws Exception;
  }

  private static List<Long> edge(int from, int to, byte kind) {
    return Arrays.asList((long) from, (long) to, (long) kind);
  }

  private static Set<Integer> setOf(Integer... values) {
    return new HashSet<>(Arrays.asList(values));
  }
}
