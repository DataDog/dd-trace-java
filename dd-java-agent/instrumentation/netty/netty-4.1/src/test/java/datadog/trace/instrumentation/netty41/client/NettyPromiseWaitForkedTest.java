package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import datadog.trace.instrumentation.netty4.promise.NettyCompletion;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.Promise;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A task blocked in {@code await} or {@code sync} of a pending promise, and a listener added to
 * one, link to the task that completes the promise, or to 0 when the completer is outside the
 * trace. Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM. The tracer, not a bare
 * engine, runs the tests: only its scope manager hooks end the segment of a waiting task.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = "integration.netty-promise.enabled", value = "true")
class NettyPromiseWaitForkedTest extends AbstractInstrumentationTest {
  static final int ROOT = 1;
  static final int OUTSIDE = 0;
  static final long WAIT_MILLIS = 120;
  static final CpaEdgeRecorder CPA = new CpaEdgeRecorder();

  private NioEventLoopGroup loop;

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
    loop = new NioEventLoopGroup(1);
  }

  @AfterEach
  void stop() throws Exception {
    loop.shutdownGracefully(0, 1, SECONDS).sync();
  }

  private Promise<String> newPromise() {
    return new DefaultPromise<>(loop.next());
  }

  /** Completes {@code promise} from a plain thread that no instrumentation traces. */
  private static Thread completeFromOutside(Promise<String> promise) {
    Thread thread =
        new Thread(
            () -> {
              sleep(WAIT_MILLIS);
              promise.setSuccess("done");
            },
            "untraced-completer");
    thread.start();
    return thread;
  }

  @Test
  void awaitOfAPromiseCompletedOutsideTheTraceLinksFromZero() throws Exception {
    Promise<String> promise = newPromise();

    underRoot(() -> {
      Thread untraced = completeFromOutside(promise);
      promise.awaitUninterruptibly();
      untraced.join();
    });

    assertEquals(Collections.singletonList(OUTSIDE), CPA.edgesInto(ROOT, COMPLETE), CPA.describe());
    assertTrue(CPA.segmentsOf(ROOT).size() >= 2, "the wait splits the root: " + CPA.describe());
  }

  @Test
  void syncOfAPromiseCompletedByATracedTaskLinksThatTask() throws Exception {
    Promise<String> promise = newPromise();
    AtomicInteger completer = new AtomicInteger(-1);

    underRoot(() -> {
      loop.next()
          .execute(() -> {
            completer.set(LogicalTasks.currentTask().id());
            sleep(WAIT_MILLIS);
            promise.setSuccess("done");
          });
      promise.sync();
    });

    assertNotEquals(-1, completer.get(), "the completer ran as a task");
    assertNotEquals(ROOT, completer.get(), "the completer is a task of its own");
    assertEquals(
        Collections.singletonList(completer.get()), CPA.edgesInto(ROOT, COMPLETE), CPA.describe());
  }

  @Test
  void awaitThatTimesOutLeavesNoEdgeForALaterCompletion() throws Exception {
    Promise<String> promise = newPromise();

    underRoot(() -> {
      assertFalse(promise.awaitUninterruptibly(30, MILLISECONDS));
      completeFromOutside(promise).join();
    });

    assertEquals(Collections.emptyList(), CPA.edgesInto(ROOT, COMPLETE), CPA.describe());
  }

  @Test
  void listenerOfAPendingPromiseCompletedOutsideTheTraceLinksFromZero() throws Exception {
    Promise<String> promise = newPromise();
    AtomicInteger listener = new AtomicInteger(-1);
    CountDownLatch ran = new CountDownLatch(1);

    underRoot(() -> {
      promise.addListener(future -> {
        listener.set(LogicalTasks.currentTask().id());
        ran.countDown();
      });
      completeFromOutside(promise);
      assertTrue(ran.await(10, SECONDS), "the listener ran");
    });

    assertNotEquals(-1, listener.get(), "the listener ran as a task");
    assertEquals(
        Collections.singletonList(OUTSIDE),
        CPA.edgesInto(listener.get(), COMPLETE),
        CPA.describe());
  }

  @Test
  void awaitOfADonePromiseRecordsNoWaitToLink() throws Exception {
    Promise<String> promise = newPromise();
    promise.setSuccess("done");

    underRoot(promise::awaitUninterruptibly);

    assertEquals(0, CPA.edgeCount(), CPA.describe());
    assertEquals(1, CPA.segmentsOf(ROOT).size(), "the root is not split: " + CPA.describe());
  }

  @Test
  void enterWaitOfASampledRootCreatesTheBridgeOfThePromise() throws Exception {
    Promise<String> promise = newPromise();
    CountingContextStore<DefaultPromise, ForeignFutureBridge> bridges =
        new CountingContextStore<>();
    CountingContextStore<CompletableFuture, LogicalFutureState> states =
        new CountingContextStore<>();

    underRoot(() -> {
      Object wait = NettyCompletion.enterWait((DefaultPromise<?>) promise, bridges, states);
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
