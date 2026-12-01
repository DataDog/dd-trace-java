package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_INLINE_DETACHED_ACTIVATIONS;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.LogicalTraceState;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.ScopeManagerTestBridge;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.RecordingSink;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.SinkIntegration;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.TaskEvent;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.Work;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Opt-in inline activations of a non-root span off the trace's tasks, as a transport callback that
 * re-activates a client span. Forked: the flag is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = PROFILING_CPA_INLINE_DETACHED_ACTIVATIONS, value = "true")
class LogicalTaskDetachedActivationForkedTest extends DDCoreJavaSpecification {
  private static final String TRANSPORT = "epollEventLoopGroup-3-1";

  private RecordingSink sink;
  private CoreTracer tracer;
  private ContinuableScopeManager scopeManager;

  @BeforeEach
  void buildTracer() {
    assertTrue(LogicalTasks.INLINE_DETACHED);
    sink = new RecordingSink();
    tracer =
        tracerBuilder()
            .writer(new ListWriter())
            .profilingContextIntegration(new SinkIntegration(sink))
            .build();
    scopeManager = ScopeManagerTestBridge.getScopeManager(tracer);
  }

  @Test
  void childSpanActivatedOnAnIdleThreadOpensNoRootSegment() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan child = tracer.buildSpan("test", "grpc.client").start();
    AtomicReference<ContextContinuation> forked = new AtomicReference<>();

    runOn(
        TRANSPORT,
        () -> {
          try (ContextScope ignored = tracer.activateSpan(child)) {
            forked.set(scopeManager.capture(scopeManager.currentContext()));
            LogicalTasks.describe(forked.get(), new Work());
          }
        });
    forked.get().release();
    scope.close();
    child.finish();
    root.finish();

    assertRootSegmentsOnlyOnTheTestThread();
    assertEquals(asList(1, 0), sink.idsOn(TRANSPORT), "its samples still carry the root");
    assertEquals(1, sink.edges.size());
    assertEquals(LogicalTraceState.ROOT_TASK_ID, sink.edges.get(0)[1], "forks still come from it");
    assertEquals(LogicalTaskSink.FORK, sink.edges.get(0)[3]);
  }

  @Test
  void childContextAttachedOnAnIdleThreadOpensNoRootSegment() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan child = tracer.buildSpan("test", "grpc.client").start();

    runOn(TRANSPORT, () -> scopeManager.attach(child).close());
    scope.close();
    child.finish();
    root.finish();

    assertRootSegmentsOnlyOnTheTestThread();
    assertEquals(asList(1, 0), sink.idsOn(TRANSPORT));
  }

  @Test
  void rootSpanActivatedOnAnotherThreadStillOpensARootSegment() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);

    runOn(TRANSPORT, () -> tracer.activateSpan(root).close());
    scope.close();
    root.finish();

    List<TaskEvent> segments = sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(2, segments.size());
    assertEquals(TRANSPORT, segments.get(0).thread);
  }

  @Test
  void childSpanActivatedInsideTheRootJoinsItsSegment() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan child = tracer.buildSpan("test", "grpc.client").start();

    tracer.activateSpan(child).close();
    scope.close();
    child.finish();
    root.finish();

    assertEquals(
        1,
        sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID).size(),
        "a child span on a thread running the root continues the root segment");
  }

  private void assertRootSegmentsOnlyOnTheTestThread() {
    List<TaskEvent> segments = sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(1, segments.size(), "no root segment on the idle thread");
    assertEquals(Thread.currentThread().getName(), segments.get(0).thread);
  }

  private static void runOn(String name, Runnable body) throws Exception {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread thread =
        new Thread(
            () -> {
              try {
                body.run();
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            name);
    thread.start();
    thread.join();
    if (failure.get() != null) {
      throw new AssertionError("thread failed", failure.get());
    }
  }
}
