package datadog.trace.instrumentation.guava10;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.CpaEdgeRecorder;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A {@code set} that loses to another completer names nobody. The future is completed by the
 * completion of the future it was delegated to ({@code setFuture}, no hook of ours), and a task of
 * the trace calls {@code set} while the completer is still inside the earlier listeners of the done
 * future: the listener that completes the bridge has not run yet. Runs against the latest Guava
 * only, the one with {@code setFuture}. Forked: {@link LogicalTasks#CONFIGURED} is read once per
 * JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class GuavaLostCompletionForkedTest extends AbstractInstrumentationTest {
  static final int OUTSIDE = 0;
  static final Executor SAME_THREAD = Runnable::run;
  static final CpaEdgeRecorder CPA = new CpaEdgeRecorder();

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
            .profilingContextIntegration(CPA)
            .build();
    TracerInstaller.forceInstallGlobalTracer(coreTracer);
    tracer = coreTracer;
  }

  @BeforeEach
  void start() {
    assertTrue(LogicalTasks.CONFIGURED);
    CPA.reset();
    pool = Executors.newFixedThreadPool(1, r -> new Thread(r, "guava-loser"));
  }

  @AfterEach
  void stop() {
    pool.shutdownNow();
  }

  @Test
  void setThatLosesToADelegatedCompletionDoesNotNameItsCaller() throws Exception {
    SettableFuture<String> future = SettableFuture.create();
    SettableFuture<String> source = SettableFuture.create();
    CountDownLatch insideListener = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch listenerRan = new CountDownLatch(1);
    AtomicInteger listener = new AtomicInteger();
    AtomicInteger loser = new AtomicInteger();

    // added outside any trace, before the bridge: it holds the completer before the bridge runs
    future.addListener(
        () -> {
          insideListener.countDown();
          await(release);
        },
        SAME_THREAD);
    assertTrue(future.setFuture(source), "the future is delegated to the source");

    underRoot(() -> {
      future.addListener(
          () -> {
            listener.set(LogicalTasks.currentTask().id());
            listenerRan.countDown();
          },
          SAME_THREAD);
      Thread untraced = new Thread(() -> source.set("source"), "untraced-completer");
      untraced.start();
      assertTrue(insideListener.await(10, SECONDS), "the completer holds the listeners");
      assertTrue(future.isDone(), "completed by the source");

      Future<Boolean> late =
          pool.submit(() -> {
            loser.set(LogicalTasks.currentTask().id());
            return future.set("late");
          });
      assertFalse(late.get(10, SECONDS), "the late set lost");
      release.countDown();
      assertTrue(listenerRan.await(10, SECONDS), "the listener ran");
      untraced.join();
    });

    assertNotEquals(0, loser.get(), "the loser is a task of the trace");
    assertNotEquals(0, listener.get(), "the listener is a task of its own");
    assertEquals(
        Collections.singletonList(OUTSIDE),
        CPA.edgesInto(listener.get(), COMPLETE),
        "the completer is the untraced thread, not the loser "
            + loser.get()
            + ": "
            + CPA.describe());
  }

  // ---- helpers

  interface Body {
    void run() throws Exception;
  }

  private static void underRoot(Body body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      body.run();
    }
    root.finish();
    CPA.awaitQuiet();
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(10, SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
