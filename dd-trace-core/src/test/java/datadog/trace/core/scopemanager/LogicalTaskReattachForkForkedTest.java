package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static java.util.Collections.singletonList;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Work forked while a callback task runs a stored request context it re-attached (as Micronaut's
 * response flow re-attaching the request context): the FORK comes from the callback's task, while
 * the re-attached context keeps its root segment. Forked: {@link LogicalTasks#CONFIGURED} is read
 * once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class LogicalTaskReattachForkForkedTest extends DDCoreJavaSpecification {
  private static final String EVENT_LOOP = "default-eventLoopGroup-3-1";
  private static final int WRITER = 2;
  private static final int CHILD = WRITER + 1;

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
  void forkInAReattachedRootContextComesFromTheTaskBelow() throws Exception {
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

    assertEquals(singletonList((long) WRITER), forkSourcesInto(CHILD), "the writer forked it");
    assertEquals(
        1, sink.segmentsOf(WRITER).size(), "the root's segment no longer splits the task's");
    assertEquals(
        0,
        sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID).stream()
            .filter(segment -> EVENT_LOOP.equals(segment.thread))
            .count(),
        "the re-attached root context opens no root segment");
    assertEquals(0, sink.segmentsOf(CHILD).size());
  }

  @Test
  void forkUnderAChildSpanOfTheReattachedContextComesFromTheTaskBelow() throws Exception {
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
              AgentSpan child =
                  tracer.buildSpan("test", "flow").asChildOf(root.spanContext()).start();
              try (ContextScope childScope = tracer.activateSpan(child)) {
                forked.set(forkedTask());
              }
              child.finish();
            }
          }
        });
    forked.get().release();
    root.finish();

    assertEquals(singletonList((long) WRITER), forkSourcesInto(CHILD));
  }

  @Test
  void storedContextCapturedWithoutReattachingItForksFromTheRoot() throws Exception {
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
            ContextContinuation continuation = scopeManager.capture(stored);
            LogicalTasks.describe(continuation, new Work());
            forked.set(continuation);
          }
        });
    forked.get().release();
    root.finish();

    assertEquals(
        singletonList((long) LogicalTraceState.ROOT_TASK_ID),
        forkSourcesInto(CHILD),
        "the writer does not run the captured context");
  }

  @Test
  void reattachedRootContextWithNoTaskBelowForksFromTheRoot() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "netty.request").start();
    Context stored;
    try (ContextScope ignored = tracer.activateSpan(root)) {
      stored = scopeManager.currentContext();
    }
    AtomicReference<ContextContinuation> forked = new AtomicReference<>();

    runOn(
        EVENT_LOOP,
        () -> {
          try (ContextScope reattached = scopeManager.attach(stored)) {
            forked.set(forkedTask());
          }
        });
    forked.get().release();
    root.finish();

    assertEquals(singletonList((long) LogicalTraceState.ROOT_TASK_ID), forkSourcesInto(WRITER));
  }

  @Test
  void taskOfAnotherTraceBelowAReattachedRootContextDoesNotForkItsWork() throws Exception {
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
    AtomicReference<ContextContinuation> forked = new AtomicReference<>();

    runOn(
        EVENT_LOOP,
        () -> {
          try (ContextScope ignored = otherTask.resume()) {
            try (ContextScope reattached = scopeManager.attach(stored)) {
              forked.set(forkedTask());
            }
          }
        });
    forked.get().release();
    root.finish();
    other.finish();

    List<long[]> forks = forksOf(root.getSpanId());
    assertEquals(1, forks.size());
    assertEquals(LogicalTraceState.ROOT_TASK_ID, forks.get(0)[1], "the root forked it");
  }

  private List<Long> forkSourcesInto(int taskId) {
    List<Long> sources = new ArrayList<>();
    synchronized (sink) {
      for (long[] edge : sink.edges) {
        if (edge[3] == LogicalTaskSink.FORK && edge[2] == taskId) {
          sources.add(edge[1]);
        }
      }
    }
    return sources;
  }

  private List<long[]> forksOf(long localRootSpanId) {
    List<long[]> forks = new ArrayList<>();
    synchronized (sink) {
      for (long[] edge : sink.edges) {
        if (edge[3] == LogicalTaskSink.FORK && edge[0] == localRootSpanId) {
          forks.add(edge);
        }
      }
    }
    return forks;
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
