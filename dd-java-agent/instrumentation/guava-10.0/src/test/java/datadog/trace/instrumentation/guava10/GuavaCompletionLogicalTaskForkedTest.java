package datadog.trace.instrumentation.guava10;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.ForeignFutureBridge;
import datadog.trace.bootstrap.instrumentation.java.concurrent.LogicalFutureState;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A task blocked in {@code AbstractFuture.get}, and a listener added to a pending future, link to
 * the task that completes the future, or to 0 when the completer is outside the trace. Forked:
 * {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class GuavaCompletionLogicalTaskForkedTest extends AbstractInstrumentationTest {
  static final int ROOT = 1;
  static final int OUTSIDE = 0;
  static final long WAIT_MILLIS = 120;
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
    pool = Executors.newFixedThreadPool(2, r -> new Thread(r, "guava-completer"));
  }

  @AfterEach
  void stop() {
    pool.shutdownNow();
  }

  @Test
  void getOfAFutureCompletedOutsideTheTraceLinksFromZero() throws Exception {
    SettableFuture<String> future = SettableFuture.create();

    underRoot(() -> {
      Thread untraced = completeLater(future, null);
      future.get();
      untraced.join();
    });

    assertEquals(Collections.singletonList(OUTSIDE), CPA.edgesInto(ROOT, COMPLETE), CPA.describe());
    assertTrue(CPA.segmentsOf(ROOT).size() >= 2, "the wait splits the root: " + CPA.describe());
  }

  @Test
  void timedGetOfAFutureCompletedOutsideTheTraceLinksFromZero() throws Exception {
    SettableFuture<String> future = SettableFuture.create();

    underRoot(() -> {
      Thread untraced = completeLater(future, null);
      future.get(10, SECONDS);
      untraced.join();
    });

    assertEquals(Collections.singletonList(OUTSIDE), CPA.edgesInto(ROOT, COMPLETE), CPA.describe());
  }

  @Test
  void getOfAFutureCompletedByATracedTaskLinksThatTask() throws Exception {
    SettableFuture<String> future = SettableFuture.create();
    AtomicInteger completer = new AtomicInteger();

    underRoot(() -> {
      pool.submit(() -> {
        completer.set(LogicalTasks.currentTask().id());
        sleep(WAIT_MILLIS);
        future.set("done");
      });
      future.get();
    });

    assertNotEquals(0, completer.get(), "the completer is a task");
    assertEquals(
        Collections.singletonList(completer.get()), CPA.edgesInto(ROOT, COMPLETE), CPA.describe());
  }

  @Test
  void getThatTimesOutLeavesNoEdgeForALaterCompletion() throws Exception {
    SettableFuture<String> future = SettableFuture.create();

    underRoot(() -> {
      assertThrows(TimeoutException.class, () -> future.get(30, MILLISECONDS));
      Thread untraced = completeLater(future, null);
      untraced.join();
    });

    assertEquals(Collections.emptyList(), CPA.edgesInto(ROOT, COMPLETE), CPA.describe());
  }

  @Test
  void listenerOfAPendingFutureCompletedOutsideTheTraceLinksFromZero() throws Exception {
    SettableFuture<String> future = SettableFuture.create();
    AtomicInteger listener = new AtomicInteger();
    CountDownLatch ran = new CountDownLatch(1);

    underRoot(() -> {
      future.addListener(
          () -> {
            listener.set(LogicalTasks.currentTask().id());
            ran.countDown();
          },
          SAME_THREAD);
      completeLater(future, null);
      assertTrue(ran.await(10, SECONDS), "the listener ran");
    });

    assertNotEquals(ROOT, listener.get(), "the listener is a task of its own");
    assertEquals(
        Collections.singletonList(OUTSIDE),
        CPA.edgesInto(listener.get(), COMPLETE),
        CPA.describe());
    assertEquals(
        Collections.singletonList(ROOT), CPA.edgesInto(listener.get(), FORK), CPA.describe());
  }

  @Test
  void listenerOfAPendingFutureCompletedByATracedTaskLinksThatTask() throws Exception {
    SettableFuture<String> future = SettableFuture.create();
    AtomicInteger listener = new AtomicInteger();
    AtomicInteger completer = new AtomicInteger();
    CountDownLatch ran = new CountDownLatch(1);

    underRoot(() -> {
      future.addListener(
          () -> {
            listener.set(LogicalTasks.currentTask().id());
            ran.countDown();
          },
          SAME_THREAD);
      pool.submit(() -> {
        completer.set(LogicalTasks.currentTask().id());
        sleep(WAIT_MILLIS);
        future.set("done");
      });
      assertTrue(ran.await(10, SECONDS), "the listener ran");
    });

    assertNotEquals(0, completer.get(), "the completer is a task");
    assertEquals(
        Collections.singletonList(completer.get()),
        CPA.edgesInto(listener.get(), COMPLETE),
        CPA.describe());
  }

  @Test
  void listenerOfADoneFutureGetsNoCompleteEdge() throws Exception {
    SettableFuture<String> future = SettableFuture.create();
    future.set("done");
    AtomicInteger listener = new AtomicInteger();
    CountDownLatch ran = new CountDownLatch(1);

    underRoot(() -> {
      future.addListener(
          () -> {
            listener.set(LogicalTasks.currentTask().id());
            ran.countDown();
          },
          SAME_THREAD);
      assertTrue(ran.await(10, SECONDS), "the listener ran");
    });

    assertNotEquals(ROOT, listener.get(), "the listener is a task of its own");
    assertEquals(Collections.emptyList(), CPA.edgesInto(listener.get(), COMPLETE), CPA.describe());
  }

  @Test
  void enterWaitOfASampledRootCreatesTheBridgeOfTheFuture() throws Exception {
    SettableFuture<String> future = SettableFuture.create();
    CountingContextStore<AbstractFuture, ForeignFutureBridge> bridges =
        new CountingContextStore<>();
    CountingContextStore<CompletableFuture, LogicalFutureState> states =
        new CountingContextStore<>();

    underRoot(() -> {
      Object wait = GuavaCompletion.enterWait(future, bridges, states);
      try {
        assertEquals(1, bridges.additions(), "the control of the unsampled test: a bridge");
      } finally {
        ForeignFutureBridge.exitWait(states, wait);
      }
    });

    assertEquals(1, bridges.size());
  }

  // ---- helpers

  interface Body {
    void run() throws Exception;
  }

  /** Completes {@code future} from a plain thread that no instrumentation traces. */
  private static Thread completeLater(SettableFuture<String> future, Throwable failure) {
    Thread thread =
        new Thread(
            () -> {
              sleep(WAIT_MILLIS);
              if (failure != null) {
                future.setException(failure);
              } else {
                future.set("done");
              }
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

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
