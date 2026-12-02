package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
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
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.Work;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A stored request context, without a task key, re-attached by a callback that a task runs (as
 * Netty's response handler finishing the server span in a write listener). Forked: {@link
 * LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class LogicalTaskReattachForkedTest extends DDCoreJavaSpecification {
  private static final String EVENT_LOOP = "default-eventLoopGroup-3-1";
  private static final int WRITER = 2;

  private RecordingSink sink;
  private CoreTracer tracer;
  private ContinuableScopeManager scopeManager;

  @BeforeEach
  void buildTracer() {
    assertTrue(LogicalTasks.CONFIGURED);
    sink = new RecordingSink();
    tracer =
        tracerBuilder()
            .writer(new ListWriter())
            .profilingContextIntegration(new SinkIntegration(sink))
            .build();
    scopeManager = ScopeManagerTestBridge.getScopeManager(tracer);
  }

  @Test
  void workInAReattachedRootContextRunsInTheRoot() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "netty.request").start();
    Context stored;
    ContextContinuation writer;
    try (ContextScope ignored = tracer.activateSpan(root)) {
      stored = scopeManager.currentContext();
      writer = forkedTask();
    }
    AtomicReference<ContextContinuation> forked = new AtomicReference<>();

    runOn(
        EVENT_LOOP,
        () -> {
          try (ContextScope ignored = writer.resume()) {
            try (ContextScope reattached = scopeManager.attach(stored)) {
              forked.set(forkedTask());
            }
          }
        });
    forked.get().release();
    root.finish();

    long[] fork = sink.edges.get(1);
    assertEquals(LogicalTraceState.ROOT_TASK_ID, fork[1], "the root forked it");
    assertEquals(WRITER + 1, fork[2]);
    assertEquals(LogicalTaskSink.FORK, fork[3]);
    assertEquals(2, sink.segmentsOf(WRITER).size(), "the root's segment splits the task's");
    assertTrue(
        sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID).stream()
            .anyMatch(segment -> EVENT_LOOP.equals(segment.thread)),
        "the re-attached root context keeps its root segment");
  }

  @Test
  void rootFinishedInAReattachedRootContextGetsASinkEdgeFromTheTaskBelow() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "netty.request").start();
    Context stored;
    ContextContinuation writer;
    try (ContextScope ignored = tracer.activateSpan(root)) {
      stored = scopeManager.currentContext();
      writer = forkedTask();
    }

    runOn(
        EVENT_LOOP,
        () -> {
          try (ContextScope ignored = writer.resume()) {
            try (ContextScope reattached = scopeManager.attach(stored)) {
              root.finish();
            }
          }
        });

    List<long[]> into = sink.edgesInto(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(1, into.size(), "the writer task completed the root");
    assertEquals(WRITER, into.get(0)[1]);
    assertEquals(LogicalTaskSink.COMPLETE, into.get(0)[3]);
    assertEquals(2, sink.segmentsOf(WRITER).size(), "segments are unchanged");
  }

  @Test
  void rootFinishedInAReattachedRootContextWithNoTaskBelowGetsNoSinkEdge() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "netty.request").start();
    Context stored;
    try (ContextScope ignored = tracer.activateSpan(root)) {
      stored = scopeManager.currentContext();
    }

    runOn(
        EVENT_LOOP,
        () -> {
          try (ContextScope reattached = scopeManager.attach(stored)) {
            root.finish();
          }
        });

    assertEquals(0, sink.edgesInto(LogicalTraceState.ROOT_TASK_ID).size());
    assertEquals(1, sink.anchors().size(), "the root still ended");
  }

  @Test
  void taskOfAnotherTraceBelowAReattachedRootContextGetsNoSinkEdge() throws Exception {
    AgentSpan other = tracer.buildSpan("test", "other.request").start();
    ContextContinuation otherTask;
    try (ContextScope ignored = tracer.activateSpan(other)) {
      otherTask = forkedTask();
    }
    AgentSpan root = tracer.buildSpan("test", "netty.request").start();
    Context stored;
    try (ContextScope ignored = tracer.activateSpan(root)) {
      stored = scopeManager.currentContext();
    }

    runOn(
        EVENT_LOOP,
        () -> {
          try (ContextScope ignored = otherTask.resume()) {
            try (ContextScope reattached = scopeManager.attach(stored)) {
              root.finish();
            }
          }
        });
    other.finish();

    for (long[] edge : sink.edgesInto(LogicalTraceState.ROOT_TASK_ID)) {
      assertEquals(other.getSpanId(), edge[0], "only the other trace's root may get an edge");
    }
  }

  private ContextContinuation forkedTask() {
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());
    return continuation;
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
