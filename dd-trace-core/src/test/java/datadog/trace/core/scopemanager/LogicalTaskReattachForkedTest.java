package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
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
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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
  void workInAReattachedRootContextRunsInTheTaskBelow() throws Exception {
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
    assertEquals(WRITER, fork[1], "the task below forked it");
    assertEquals(WRITER + 1, fork[2]);
    assertEquals(LogicalTaskSink.FORK, fork[3]);
    assertEquals(1, sink.segmentsOf(WRITER).size(), "the task's segment is not split");
    assertTrue(
        sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID).stream()
            .noneMatch(segment -> EVENT_LOOP.equals(segment.thread)),
        "the re-attached root context opens no root segment");
  }

  @Test
  void reattachedRootContextRunsInTheTaskBelowAndLeavesItsSegmentWhole() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "netty.request").start();
    Context stored;
    ContextContinuation writer;
    try (ContextScope ignored = tracer.activateSpan(root)) {
      stored = scopeManager.currentContext();
      writer = forkedTask();
    }
    AtomicInteger inside = new AtomicInteger();
    AtomicInteger afterPop = new AtomicInteger();

    runOn(
        EVENT_LOOP,
        () -> {
          try (ContextScope ignored = writer.resume()) {
            try (ContextScope reattached = scopeManager.attach(stored)) {
              inside.set(runningTaskId());
            }
            afterPop.set(runningTaskId());
          }
        });
    root.finish();

    assertEquals(WRITER, inside.get(), "the task below runs the re-attached context");
    assertEquals(WRITER, afterPop.get());
    assertEquals(1, sink.segmentsOf(WRITER).size(), "one segment, neither split nor restarted");
    assertEquals(
        0,
        sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID).stream()
            .filter(segment -> EVENT_LOOP.equals(segment.thread))
            .count());
    assertFalse(
        sink.idsOn(EVENT_LOOP).contains(LogicalTraceState.ROOT_TASK_ID),
        "the profiler never sees the root's id on the task's thread: " + sink.idsOn(EVENT_LOOP));
    for (TaskEvent segment : sink.segmentsOf(WRITER)) {
      assertEquals(0, segment.flags & LogicalTaskSink.ROOT_FALLBACK);
    }
  }

  @Test
  void spanActivatedInAReattachedRootContextRunsInTheTaskTwoActivationsBelow() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "netty.request").start();
    Context stored;
    ContextContinuation writer;
    try (ContextScope ignored = tracer.activateSpan(root)) {
      stored = scopeManager.currentContext();
      writer = forkedTask();
    }
    AtomicInteger inside = new AtomicInteger();

    runOn(
        EVENT_LOOP,
        () -> {
          try (ContextScope ignored = writer.resume()) {
            try (ContextScope reattached = scopeManager.attach(stored)) {
              AgentSpan child = tracer.buildSpan("test", "netty.child").start();
              try (ContextScope activated = tracer.activateSpan(child)) {
                inside.set(runningTaskId());
              }
              child.finish();
            }
          }
        });
    root.finish();

    assertEquals(WRITER, inside.get(), "the walk passes the keyless activations to the task");
    assertEquals(1, sink.segmentsOf(WRITER).size(), "one segment, neither split nor restarted");
    assertFalse(
        sink.idsOn(EVENT_LOOP).contains(LogicalTraceState.ROOT_TASK_ID),
        "the profiler never sees the root's id on the task's thread: " + sink.idsOn(EVENT_LOOP));
  }

  @Test
  void findingTheTaskBelowAReattachedRootContextAllocatesNothing() throws Exception {
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    assumeTrue(threads.isThreadAllocatedMemorySupported());
    AgentSpan root = tracer.buildSpan("test", "netty.request").start();
    Context stored;
    ContextContinuation writer;
    try (ContextScope ignored = tracer.activateSpan(root)) {
      stored = scopeManager.currentContext();
      writer = forkedTask();
    }
    AtomicLong allocated = new AtomicLong(-1);
    AtomicInteger found = new AtomicInteger();

    runOn(
        EVENT_LOOP,
        () -> {
          try (ContextScope ignored = writer.resume()) {
            try (ContextScope reattached = scopeManager.attach(stored)) {
              Context current = scopeManager.currentContext();
              LogicalTraceState trace = LogicalTasks.traceOf(current);
              long thread = Thread.currentThread().getId();
              found.set(scopeManager.reattachingTask(current, trace).id());
              // the first calls run interpreted or C1-compiled, which never elides an iterator
              long before = threads.getThreadAllocatedBytes(thread);
              for (int i = 0; i < 1_000; i++) {
                scopeManager.reattachingTask(current, trace);
              }
              allocated.set(threads.getThreadAllocatedBytes(thread) - before);
            }
          }
        });
    root.finish();

    assertEquals(WRITER, found.get(), "the walk reached the task below");
    assertTrue(allocated.get() >= 0 && allocated.get() < 1_024, "allocated " + allocated.get());
  }

  @Test
  void reattachedRootContextOnTheRootThreadStaysTheRoot() {
    AgentSpan root = tracer.buildSpan("test", "netty.request").start();
    Context stored;
    try (ContextScope ignored = tracer.activateSpan(root)) {
      stored = scopeManager.currentContext();
      try (ContextScope reattached = scopeManager.attach(stored)) {
        assertEquals(LogicalTraceState.ROOT_TASK_ID, runningTaskId());
      }
    }
    root.finish();

    assertEquals(1, sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID).size());
    assertEquals(
        0,
        sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID).get(0).flags
            & LogicalTaskSink.ROOT_FALLBACK);
  }

  @Test
  void reattachedRootContextWithNoTaskBelowStaysAFlaggedRootFallback() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "netty.request").start();
    Context stored;
    try (ContextScope ignored = tracer.activateSpan(root)) {
      stored = scopeManager.currentContext();
    }
    AtomicInteger inside = new AtomicInteger();

    runOn(
        EVENT_LOOP,
        () -> {
          try (ContextScope reattached = scopeManager.attach(stored)) {
            inside.set(runningTaskId());
          }
        });
    root.finish();

    assertEquals(LogicalTraceState.ROOT_TASK_ID, inside.get(), "no task below: the root");
    List<TaskEvent> onTheLoop = new ArrayList<>();
    for (TaskEvent segment : sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID)) {
      if (EVENT_LOOP.equals(segment.thread)) {
        onTheLoop.add(segment);
      }
    }
    assertEquals(1, onTheLoop.size());
    assertEquals(
        LogicalTaskSink.ROOT_FALLBACK, onTheLoop.get(0).flags & LogicalTaskSink.ROOT_FALLBACK);
  }

  @Test
  void reattachedRootContextOverATaskOfAnotherTraceStaysAFlaggedRootFallback() throws Exception {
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
    AtomicInteger inside = new AtomicInteger();

    runOn(
        EVENT_LOOP,
        () -> {
          try (ContextScope ignored = otherTask.resume()) {
            try (ContextScope reattached = scopeManager.attach(stored)) {
              inside.set(runningTaskId());
            }
          }
        });
    other.finish();
    root.finish();

    assertEquals(LogicalTraceState.ROOT_TASK_ID, inside.get(), "the thread left the root's trace");
    long fallbacks =
        sink.tasks.stream()
            .filter(segment ->
                segment.localRootSpanId == root.getSpanId()
                    && EVENT_LOOP.equals(segment.thread)
                    && (segment.flags & LogicalTaskSink.ROOT_FALLBACK) != 0)
            .count();
    assertEquals(1, fallbacks, "the root keeps its fallback segment on a foreign task's thread");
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
    assertEquals(1, sink.segmentsOf(WRITER).size(), "the re-attached context splits no segment");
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

  /**
   * The id of the task {@link LogicalTasks#currentTask()} names for the active context of this
   * test's scope manager (which is not the global context manager that the method reads).
   */
  private int runningTaskId() {
    Context current = scopeManager.currentContext();
    LogicalTraceState trace = LogicalTasks.traceOf(current);
    LogicalTask below = scopeManager.reattachingTask(current, trace);
    return below != null ? below.id() : LogicalTasks.taskOf(current).id();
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
