package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextHandle;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Bounded client calls issued by a virtual thread, as a blocking socket read parks it. Forked: the
 * CPA engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadClientCallForkedTest extends AbstractInstrumentationTest {
  private static final String TYPE = LogicalTasks.boundedCallType("test-client", "db");
  private static final CpaRecorder PROFILING = new CpaRecorder();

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
  }

  @Test
  void callThatParksTheVirtualThreadCompletesItsTaskWhenItRemounts() throws Exception {
    runClientCallOnVirtualThread(true);

    // tasks: 1 root, 2 the virtual thread, 3 the call
    assertEquals(
        List.of(new CpaRecorder.Edge(3, 2, LogicalTaskSink.COMPLETE)),
        PROFILING.edges(LogicalTaskSink.COMPLETE),
        "the call completes the virtual thread's task once: at the wake");
    assertEquals(1, bounded(), "the call is recorded by one bounded marker segment");
  }

  @Test
  void forkOfACallThatParksTheVirtualThreadIsStampedAtTheStartOfTheCall() throws Exception {
    runClientCallOnVirtualThread(true);

    // tasks: 1 root, 2 the virtual thread, 3 the call; the wake sends the FORK, long after the
    // start
    assertEquals(
        1, PROFILING.edges(LogicalTaskSink.FORK).stream().filter(e -> e.to() == 3).count());
    assertEquals(
        callStart,
        PROFILING.forkTick(3),
        "the FORK carries the tick the call began at, not the tick of the wake that sent it");
  }

  @Test
  void callThatParksTheVirtualThreadSeveralTimesCompletesItsTaskOnce() throws Exception {
    runSynchronousCall(() -> {
      LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
      LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
      LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
    });

    assertEquals(
        List.of(new CpaRecorder.Edge(3, 2, LogicalTaskSink.COMPLETE)),
        PROFILING.edges(LogicalTaskSink.COMPLETE),
        "one edge for the call, however often the thread remounted");
  }

  @Test
  void callBlockedInASocketReadCompletesItsTaskOnce() throws Exception {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread responder =
          new Thread(() -> {
            try (Socket accepted = server.accept()) {
              Thread.sleep(50);
              accepted.getOutputStream().write(1);
            } catch (Exception e) {
              // the client side's assertions report the missing response
            }
          });
      responder.start();
      boolean[] read = new boolean[1];
      runSynchronousCall(() -> {
        try (Socket socket = new Socket(server.getInetAddress(), server.getLocalPort());
            InputStream in = socket.getInputStream()) {
          read[0] = in.read() == 1;
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      });
      responder.join();

      assertTrue(read[0], "the virtual thread read the response");
    }
    assertEquals(
        List.of(new CpaRecorder.Edge(3, 2, LogicalTaskSink.COMPLETE)),
        PROFILING.edges(LogicalTaskSink.COMPLETE),
        "the call completes the task once");
  }

  @Test
  void unrelatedScopeSwapOfAMountedVirtualThreadInsideACallAddsNoEdge() throws Exception {
    runSynchronousCall(() -> {
      for (int i = 0; i < 3; i++) {
        ContextHandle saved = Context.root().swap();
        saved.swap();
      }
    });

    assertEquals(
        List.of(),
        PROFILING.edges(LogicalTaskSink.COMPLETE),
        "the thread never unmounted: the swaps are not the call waking it");
  }

  @Test
  void callThatNeverParksTheVirtualThreadCompletesItsTaskAtTheFinish() throws Exception {
    runClientCallOnVirtualThread(false);

    assertEquals(
        List.of(new CpaRecorder.Edge(3, 2, LogicalTaskSink.COMPLETE)),
        PROFILING.edges(LogicalTaskSink.COMPLETE),
        "a thread that stayed mounted is split at the finish, like a platform thread");
    assertEquals(1, bounded());
  }

  @Test
  void asynchronousCallFollowedByASleepOfTheVirtualThreadExplainsNothing() throws Exception {
    CountDownLatch slept = new CountDownLatch(1);
    AgentSpan[] issued = new AgentSpan[1];
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      Thread thread =
          Thread.ofVirtual()
              .start(() -> {
                AgentSpan client = startSpan("test", "client.op");
                // the enqueue: the span is active only while the call is issued
                try (ContextScope enqueue = activateSpan(client)) {
                  LogicalTasks.forkClientCall(client, TYPE);
                }
                issued[0] = client;
                // the thread unmounts and remounts without having waited for the call
                sleepMillis(30);
                slept.countDown();
              });
      assertTrue(slept.await(10, TimeUnit.SECONDS), "virtual thread did not wake");
      assertTrue(thread.join(Duration.ofSeconds(10)), "virtual thread did not finish");
    }
    // the response arrives later, on another thread
    issued[0].finish();
    root.finish();

    assertTrue(
        PROFILING.segments().stream().filter(s -> s.taskId() == 2).count() >= 2,
        "the virtual thread unmounted and remounted: its task has a segment before and after");
    assertEquals(1, bounded(), "the call is recorded by one bounded marker segment");
    assertEquals(
        List.of(),
        PROFILING.edges(LogicalTaskSink.COMPLETE),
        "the thread did not block in the call: the sleep is not the call's time");
  }

  @Test
  void callOfAVirtualThreadWithoutLiveTraceStateAddsNoEdge() throws Exception {
    Thread thread = Thread.ofVirtual().start(() -> LockSupport.parkNanos(1_000_000));
    assertTrue(thread.join(Duration.ofSeconds(10)));

    assertTrue(PROFILING.edges(LogicalTaskSink.COMPLETE).isEmpty());
  }

  private static void sleepMillis(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private long bounded() {
    return PROFILING.segments().stream().filter(s -> TYPE.equals(s.taskType())).count();
  }

  private void runClientCallOnVirtualThread(boolean parks) throws Exception {
    runSynchronousCall(
        parks ? () -> LockSupport.parkNanos(Duration.ofMillis(30).toNanos()) : () -> {});
  }

  // the tick the bounded call of the last runSynchronousCall began at
  private volatile long callStart;

  /** Runs {@code inCall} on a virtual thread inside a synchronous bounded call. */
  private void runSynchronousCall(Runnable inCall) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      Thread thread =
          Thread.ofVirtual()
              .start(() -> {
                AgentSpan client = startSpan("test", "client.op");
                // a synchronous client keeps its span active until the call returns
                try (ContextScope scope = activateSpan(client)) {
                  LogicalTasks.forkClientCall(client, TYPE);
                  callStart = LogicalTasks.openClientCall(client).forkTicks();
                  inCall.run();
                }
                client.finish();
              });
      assertTrue(thread.join(Duration.ofSeconds(10)), "virtual thread did not finish");
    }
    root.finish();
  }
}
