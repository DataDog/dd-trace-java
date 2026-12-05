package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.instrumentation.netty4.promise.NettyCompletion;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.Promise;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * With CPA configured but no root sampled, a blocking {@code await} and a listener of a pending
 * promise record no segment and no edge, and the promises still complete; the helper of the wait
 * hook creates no {@link ForeignFutureBridge} and stores no context. Forked: {@link
 * LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "0")
@WithConfig(key = "integration.netty-promise.enabled", value = "true")
class NettyPromiseWaitUnsampledForkedTest extends AbstractInstrumentationTest {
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

  @Test
  void awaitOfAPendingPromiseOfAnUnsampledRootRecordsNothing() throws Exception {
    Promise<String> promise = new DefaultPromise<>(loop.next());

    underRoot(() -> {
      Thread untraced = completeLater(promise);
      promise.awaitUninterruptibly();
      untraced.join();
    });

    assertEquals("done", promise.getNow());
    assertEquals(0, CPA.edgeCount(), CPA.describe());
    assertTrue(CPA.segments().isEmpty(), CPA.describe());
  }

  @Test
  void listenerOfAPendingPromiseOfAnUnsampledRootRecordsNothing() throws Exception {
    Promise<String> promise = new DefaultPromise<>(loop.next());
    CountDownLatch ran = new CountDownLatch(1);

    underRoot(() -> {
      promise.addListener(future -> ran.countDown());
      completeLater(promise);
      assertTrue(ran.await(10, SECONDS), "the listener ran");
    });

    assertEquals(0, CPA.edgeCount(), CPA.describe());
    assertTrue(CPA.segments().isEmpty(), CPA.describe());
  }

  @Test
  void enterWaitOfAnUnsampledRootCreatesNoBridgeAndStoresNothing() throws Exception {
    Promise<String> promise = new DefaultPromise<>(loop.next());
    CountingContextStore<DefaultPromise, ForeignFutureBridge> bridges =
        new CountingContextStore<>();
    CountingContextStore<CompletableFuture, LogicalFutureState> states =
        new CountingContextStore<>();

    underRoot(() -> {
      Object wait = NettyCompletion.enterWait((DefaultPromise<?>) promise, bridges, states);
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

  interface Body {
    void run() throws Exception;
  }

  private static Thread completeLater(Promise<String> promise) {
    Thread thread =
        new Thread(
            () -> {
              try {
                Thread.sleep(60);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              promise.setSuccess("done");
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
