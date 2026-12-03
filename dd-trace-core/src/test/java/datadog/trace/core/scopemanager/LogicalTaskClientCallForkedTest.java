package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.LogicalTraceState;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.RecordingSink;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.SinkIntegration;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Bounded client calls: the remote call task a client span forks, and the wait of the caller it
 * ends when the span finishes. Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class LogicalTaskClientCallForkedTest extends DDCoreJavaSpecification {
  private static final String TYPE = LogicalTasks.boundedCallType("test-client", "db");
  private static final int ROOT = LogicalTraceState.ROOT_TASK_ID;

  private RecordingSink sink;
  private CoreTracer tracer;

  @BeforeEach
  void buildTracer() {
    assertTrue(LogicalTasks.CONFIGURED);
    sink = new RecordingSink();
    tracer =
        tracerBuilder()
            .writer(new ListWriter())
            .profilingContextIntegration(new SinkIntegration(sink))
            .build();
  }

  @Test
  void typeNamesTheComponentTheBoundAndTheService() {
    assertEquals("remote:test-client:bounded:db", TYPE);
    assertEquals("remote:okhttp:bounded:", LogicalTasks.boundedCallType("okhttp", null));
  }

  @Test
  void callFinishedByAnotherThreadOnlyClosesAndEndsNoWait() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();

    LogicalTasks.forkClientCall(client, TYPE);
    runOnOtherThread(client::finish);
    scope.close();
    root.finish();

    long[] fork = edge(FORK);
    assertEquals(0, sink.edgesOfKind(COMPLETE), "no wait ended: the issuing thread never blocked");
    assertEquals(1, sink.segmentsOf(ROOT).size(), "the issuing thread's segment is whole");
    assertEquals(1, sink.segmentsOf((int) fork[2]).size(), "the closed call is still recorded");
  }

  @Test
  void callIssuedByARemoteCallsOwnCallbackForksNoCall() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    LogicalTask outer = LogicalTasks.forkRemoteCall(root, "remote:test:UNARY:svc/m");
    ContextScope inside = LogicalTasks.attachRemoteCall(root, outer);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();

    LogicalTasks.forkClientCall(client, TYPE);
    client.finish();
    inside.close();
    scope.close();
    root.finish();

    assertEquals(1, sink.edgesOfKind(FORK), "only the outer call was forked");
    assertEquals(0, sink.edgesOfKind(COMPLETE));
  }

  @Test
  void spanThatAlreadyHasACallForksNoSecondOne() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();

    LogicalTasks.forkClientCall(client, TYPE);
    LogicalTasks.forkClientCall(client, TYPE);
    client.finish();
    scope.close();
    root.finish();

    assertEquals(1, sink.edgesOfKind(FORK));
  }

  @Test
  void callOfAnUnsampledTraceForksNothing() {
    LogicalTasks unsampled = new LogicalTasks(sink, 0.0, 5000, SECONDS.toNanos(60));
    LogicalTasks.install(unsampled);
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();

    LogicalTasks.forkClientCall(client, TYPE);
    client.finish();
    scope.close();
    root.finish();

    assertTrue(sink.tasks.isEmpty(), "no segment of an unsampled trace");
    assertTrue(sink.edges.isEmpty(), "no edge of an unsampled trace");
  }

  private long[] edge(byte kind) {
    for (long[] edge : sink.edges) {
      if (edge[3] == kind) {
        return edge;
      }
    }
    throw new AssertionError("no edge of kind " + kind + " in " + sink.edges.size() + " edges");
  }

  private static void runOnOtherThread(Runnable body) throws Exception {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread worker =
        new Thread(
            () -> {
              try {
                body.run();
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            "cpa-client-other");
    worker.start();
    worker.join();
    if (failure.get() != null) {
      throw new AssertionError("worker failed", failure.get());
    }
  }
}
