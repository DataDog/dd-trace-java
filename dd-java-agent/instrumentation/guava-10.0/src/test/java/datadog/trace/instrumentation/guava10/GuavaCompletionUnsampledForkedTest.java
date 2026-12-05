package datadog.trace.instrumentation.guava10;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.SettableFuture;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.CountingContextStore;
import datadog.trace.agent.test.CpaEdgeRecorder;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.ForeignFutureBridge;
import datadog.trace.bootstrap.instrumentation.java.concurrent.LogicalFutureState;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * With CPA configured but no root sampled, a blocking {@code get} and a listener of a pending
 * future record no segment and no edge, and the futures still complete and return their value; the
 * helpers of the hooks create no {@link ForeignFutureBridge} and store no context. Forked: {@link
 * LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "0")
class GuavaCompletionUnsampledForkedTest extends AbstractInstrumentationTest {
  static final CpaEdgeRecorder CPA = new CpaEdgeRecorder();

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
  }

  @Test
  void getOfAPendingFutureOfAnUnsampledRootRecordsNothing() throws Exception {
    SettableFuture<String> future = SettableFuture.create();
    String[] value = new String[1];

    underRoot(() -> {
      Thread untraced = completeLater(future);
      value[0] = future.get();
      untraced.join();
    });

    assertEquals("done", value[0]);
    assertEquals(0, CPA.edgeCount(), CPA.describe());
    assertTrue(CPA.segments().isEmpty(), CPA.describe());
  }

  @Test
  void listenerOfAPendingFutureOfAnUnsampledRootRecordsNothing() throws Exception {
    SettableFuture<String> future = SettableFuture.create();
    CountDownLatch ran = new CountDownLatch(1);

    underRoot(() -> {
      future.addListener(ran::countDown, Runnable::run);
      completeLater(future);
      assertTrue(ran.await(10, SECONDS), "the listener ran");
    });

    assertEquals(0, CPA.edgeCount(), CPA.describe());
    assertTrue(CPA.segments().isEmpty(), CPA.describe());
  }

  @Test
  void enterWaitOfAnUnsampledRootCreatesNoBridgeAndStoresNothing() throws Exception {
    SettableFuture<String> future = SettableFuture.create();
    CountingContextStore<AbstractFuture, ForeignFutureBridge> bridges =
        new CountingContextStore<>();
    CountingContextStore<CompletableFuture, LogicalFutureState> states =
        new CountingContextStore<>();

    underRoot(() -> {
      Object wait = GuavaCompletion.enterWait(future, bridges, states);
      try {
        assertFalse(wait instanceof LogicalTask, "an unsampled root has no task to wait: " + wait);
      } finally {
        if (wait != null) {
          ForeignFutureBridge.exitWait(states, wait);
        }
      }
    });

    assertEquals(0, bridges.additions());
    assertEquals(0, bridges.size());
    assertEquals(0, states.additions());
    assertEquals(0, states.size());
  }

  @Test
  void listenerOfAnUnsampledRootCreatesNoBridgeAndStoresNothing() throws Exception {
    SettableFuture<String> future = SettableFuture.create();
    CountingContextStore<AbstractFuture, ForeignFutureBridge> bridges =
        new CountingContextStore<>();
    CountingContextStore<CompletableFuture, LogicalFutureState> states =
        new CountingContextStore<>();

    underRoot(() -> {
      // a local of the lambda body: a bootstrap class is not allowed in a method signature
      State listener = State.FACTORY.create();
      GuavaCompletion.awaitCompletion(future, listener, bridges, states);
      assertNull(listener.logicalTask(), "an unsampled root has no listener task");
    });

    assertEquals(0, bridges.additions());
    assertEquals(0, bridges.size());
    assertEquals(0, states.additions());
    assertEquals(0, states.size());
  }

  @Test
  void completionOfAFutureNobodyWaitedOnCreatesNoBridge() {
    SettableFuture<String> future = SettableFuture.create();
    CountingContextStore<AbstractFuture, ForeignFutureBridge> bridges =
        new CountingContextStore<>();

    GuavaCompletion.onCompletion(future, bridges);

    assertEquals(0, bridges.additions());
    assertEquals(0, bridges.size());
  }

  // ---- helpers

  interface Body {
    void run() throws Exception;
  }

  private static Thread completeLater(SettableFuture<String> future) {
    Thread thread =
        new Thread(
            () -> {
              try {
                Thread.sleep(60);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              future.set("done");
            },
            "untraced-completer");
    thread.start();
    return thread;
  }

  private static void underRoot(Body body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      body.run();
    }
    root.finish();
    CPA.awaitQuiet();
  }
}
