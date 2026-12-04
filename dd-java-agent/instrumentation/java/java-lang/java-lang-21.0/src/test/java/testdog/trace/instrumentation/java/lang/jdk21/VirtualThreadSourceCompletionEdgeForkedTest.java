package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A dependent stage of a future that a virtual thread completes gets one edge from the task of that
 * virtual thread, stamped before the stage runs or is dispatched. The source is the dependent of a
 * {@code whenComplete} of another future, as the JDK HttpClient's: the JDK then runs the stage
 * ahead of any callback registered after it. Forked: the CPA engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadSourceCompletionEdgeForkedTest extends AbstractInstrumentationTest {
  private static final CpaRecorder PROFILING = new CpaRecorder();

  private ExecutorService pool;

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
  void reset() {
    PROFILING.reset();
    pool = Executors.newFixedThreadPool(2, r -> new Thread(r, "dependent-pool"));
  }

  @AfterEach
  void shutDown() {
    pool.shutdownNow();
  }

  @Test
  void stageRunInlineByTheCompletingVirtualThreadGetsTheEdgeBeforeItRuns() throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();
    CompletableFuture<String> source = untraced(() -> promise.whenComplete((v, e) -> {}));
    AtomicLong started = new AtomicLong();

    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      CompletableFuture<Integer> stage =
          source.thenApply(value -> {
            started.set(System.nanoTime());
            return value.length();
          });
      completeOnAVirtualThread(promise);
      assertEquals(1, stage.get(10, TimeUnit.SECONDS));
    }
    root.finish();

    // tasks: 2 the stage, 3 the virtual thread
    assertOneEdgeBefore(started.get());
  }

  @Test
  void stageDispatchedByTheCompletingVirtualThreadGetsTheEdgeBeforeTheDispatch() throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();
    CompletableFuture<String> source = untraced(() -> promise.whenComplete((v, e) -> {}));
    AtomicLong dispatched = new AtomicLong();
    Executor recording =
        task -> {
          dispatched.compareAndSet(0, System.nanoTime());
          pool.execute(task);
        };

    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      CompletableFuture<Integer> stage = source.thenApplyAsync(String::length, recording);
      completeOnAVirtualThread(promise);
      assertEquals(1, stage.get(10, TimeUnit.SECONDS));
    }
    root.finish();

    assertOneEdgeBefore(dispatched.get());
  }

  private static void assertOneEdgeBefore(long before) {
    List<CpaRecorder.TimedEdge> edges = PROFILING.edgesInto(2, COMPLETE);
    assertEquals(1, edges.size(), "one COMPLETE edge into the stage: " + edges);
    assertEquals(3, edges.get(0).from(), "from the task of the virtual thread: " + edges);
    assertTrue(before != 0, "the stage was dispatched or run");
    assertTrue(
        edges.get(0).nanos() < before,
        "stamped at the completion of the source, before the stage: edge "
            + edges.get(0).nanos()
            + " stage "
            + before);
  }

  private static void completeOnAVirtualThread(CompletableFuture<String> promise)
      throws InterruptedException {
    Thread thread = Thread.ofVirtual().start(() -> promise.complete("v"));
    assertTrue(thread.join(Duration.ofSeconds(10)), "virtual thread did not finish");
  }

  /** Makes {@code body}'s futures on a context of no trace, so they carry no CPA state. */
  private static <T> T untraced(java.util.function.Supplier<T> body) {
    try (ContextScope ignored = Context.root().attach()) {
      return body.get();
    }
  }
}
