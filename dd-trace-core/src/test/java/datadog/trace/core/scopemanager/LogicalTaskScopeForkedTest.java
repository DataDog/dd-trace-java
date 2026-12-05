package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_BUDGET;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_BUDGET_EXTRA_RATE;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_TTL;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextHandle;
import datadog.context.ContextScope;
import datadog.trace.api.EndpointTracker;
import datadog.trace.api.profiling.Timing;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.LogicalTraceState;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.ScopeManagerTestBridge;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(
    key = PROFILING_CPA_BUDGET_EXTRA_RATE,
    value = "0") // the budget tests need a fixed budget
class LogicalTaskScopeForkedTest extends DDCoreJavaSpecification {
  private static final String WORKER = "cpa-worker-7";
  private static final String OTHER_WORKER = "cpa-other-3";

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
  void rootTaskEmitsItsActiveSegmentAndOneAnchorAtRootSpanFinish() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    assertEquals(asList(1), sink.idsOn(Thread.currentThread()));

    scope.close();
    root.finish();

    assertEquals(asList(1, 0), sink.idsOn(Thread.currentThread()));
    assertTrue(sink.edges.isEmpty());
    assertEquals(2, sink.tasks.size());
    List<TaskEvent> segments = sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(1, segments.size());
    TaskEvent segment = segments.get(0);
    assertEquals(LogicalTaskSink.READY_KNOWN, segment.flags);
    assertEquals(root.getSpanId(), segment.localRootSpanId);
    assertEquals(root.getSpanId(), segment.spanId);
    assertEquals(Thread.currentThread().getName(), segment.thread);
    List<TaskEvent> anchors = sink.anchors();
    assertEquals(1, anchors.size());
    TaskEvent anchor = anchors.get(0);
    assertEquals(LogicalTaskSink.ANCHOR | LogicalTaskSink.READY_KNOWN, anchor.flags);
    assertEquals(root.getSpanId(), anchor.localRootSpanId);
    assertEquals(root.getSpanId(), anchor.spanId);
    assertEquals(LogicalTraceState.ROOT_TASK_ID, anchor.taskId);
    assertEquals("root.op", anchor.taskType);
    assertEquals(anchor.startTicks, anchor.readyTicks);
    assertEquals(anchor.startTicks, segment.readyTicks, "the root is ready when its span starts");
    assertTrue(anchor.startTicks < segment.startTicks);
    assertTrue(segment.startTicks < segment.endTicks);
    assertTrue(segment.endTicks < anchor.endTicks);
  }

  @Test
  void rootSpanActivatedOnAnotherThreadEmitsARootSegmentThere() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);

    runOnWorker(() -> tracer.activateSpan(root).close());
    scope.close();
    root.finish();

    List<TaskEvent> segments = sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(2, segments.size());
    assertEquals(WORKER, segments.get(0).thread);
    assertEquals(Thread.currentThread().getName(), segments.get(1).thread);
    assertEquals(1, sink.anchors().size());
    assertEquals(asList(1, 0), sink.idsOn(WORKER));
  }

  @Test
  void childSpanActivatedOnAnotherThreadEmitsARootSegmentByDefault() throws Exception {
    assertFalse(LogicalTasks.INLINE_DETACHED);
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan child = tracer.buildSpan("test", "child.op").start();

    runOnWorker(() -> tracer.activateSpan(child).close());
    scope.close();
    child.finish();
    root.finish();

    List<TaskEvent> segments = sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(2, segments.size());
    assertEquals(WORKER, segments.get(0).thread);
  }

  @Test
  void rootSegmentOnTheThreadThatStartedTheRootCarriesNoFallbackFlag() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan child = tracer.buildSpan("test", "child.op").start();
    tracer.activateSpan(child).close();
    scope.close();
    child.finish();
    root.finish();

    List<TaskEvent> segments = sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(1, segments.size());
    assertEquals(LogicalTaskSink.READY_KNOWN, segments.get(0).flags);
  }

  @Test
  void rootSegmentOnAnotherThreadWithoutATaskKeyIsFlaggedRootFallback() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan child = tracer.buildSpan("test", "child.op").start();

    runOnWorker(() -> tracer.activateSpan(root).close());
    runOnWorker(OTHER_WORKER, () -> tracer.activateSpan(child).close());
    scope.close();
    child.finish();
    root.finish();

    byte fallback = LogicalTaskSink.READY_KNOWN | LogicalTaskSink.ROOT_FALLBACK;
    List<TaskEvent> segments = sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(3, segments.size());
    for (TaskEvent segment : segments) {
      byte expected = segment.thread.equals(Thread.currentThread().getName()) ? 2 : fallback;
      assertEquals(expected, segment.flags, "segment on " + segment.thread);
    }
    assertEquals(0, sink.anchors().get(0).flags & LogicalTaskSink.ROOT_FALLBACK);
  }

  @Test
  void forkedTaskOnAnotherThreadIsNotFlaggedRootFallback() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());

    runOnWorker(() -> continuation.resume().close());
    scope.close();
    root.finish();

    List<TaskEvent> segments = sink.segmentsOf(2);
    assertEquals(1, segments.size());
    assertEquals(LogicalTaskSink.READY_KNOWN, segments.get(0).flags);
    assertEquals(asList(2, 0), sink.idsOn(WORKER));
  }

  @Test
  void rootStartedInsideAnotherTraceTaskOnAnotherThreadIsFlaggedRootFallback() throws Exception {
    AgentSpan rootA = tracer.buildSpan("test", "a.op").start();
    ContextScope scopeA = tracer.activateSpan(rootA);
    AgentSpan rootB = tracer.buildSpan("test", "b.op").ignoreActiveSpan().start();
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());

    runOnWorker(() -> {
      try (ContextScope ignored = continuation.resume()) {
        // the context still names trace A's task, which is not a task of B
        tracer.activateSpan(rootB).close();
      }
    });
    scopeA.close();
    rootA.finish();
    rootB.finish();

    List<TaskEvent> segments = sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID);
    TaskEvent ofB = null;
    for (TaskEvent segment : segments) {
      if (segment.localRootSpanId == rootB.getSpanId()) {
        ofB = segment;
      }
    }
    assertNotNull(ofB, "a root segment of trace B");
    assertEquals(LogicalTaskSink.READY_KNOWN | LogicalTaskSink.ROOT_FALLBACK, ofB.flags);
    for (TaskEvent segment : sink.segmentsOf(2)) {
      assertEquals(LogicalTaskSink.READY_KNOWN, segment.flags, "trace A's task is by its key");
    }
  }

  @Test
  void nestedTaskSplitsTheRootSegment() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation nested = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(nested, new Work());

    try (ContextScope ignored = nested.resume()) {
      assertEquals(2, LogicalTasks.taskOf(scopeManager.currentContext()).id());
    }
    scope.close();
    root.finish();

    assertEquals(asList(1, 2, 1, 0), sink.idsOn(Thread.currentThread()));
    List<TaskEvent> rootSegments = sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID);
    List<TaskEvent> nestedSegments = sink.segmentsOf(2);
    assertEquals(2, rootSegments.size());
    assertEquals(1, nestedSegments.size());
    assertEquals(rootSegments.get(0).endTicks, nestedSegments.get(0).startTicks);
    assertEquals(nestedSegments.get(0).endTicks, rootSegments.get(1).startTicks);
  }

  @Test
  void inlineSubtaskOfTheRootDoesNotSplitOrDuplicateTheRootSegment() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation here = scopeManager.capture(scopeManager.currentContext());
    ContextContinuation elsewhere = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.inline(here);
    LogicalTasks.inline(elsewhere);

    try (ContextScope ignored = here.resume()) {
      assertTrue(LogicalTasks.taskOf(scopeManager.currentContext()).isInline());
    }
    runOnWorker(OTHER_WORKER, () -> elsewhere.resume().close());
    scope.close();
    root.finish();

    assertEquals(1, sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID).size());
    assertEquals(asList(1, 0), sink.idsOn(OTHER_WORKER), "its samples carry the root's id");
    assertEquals(asList(1, 1, 1, 0), sink.idsOn(Thread.currentThread()));
  }

  @Test
  void continuationRunsADescribedForkedTask() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());
    AtomicReference<LogicalTask> running = new AtomicReference<>();

    runOnWorker(() -> {
      try (ContextScope ignored = continuation.resume()) {
        running.set(LogicalTasks.taskOf(scopeManager.currentContext()));
      }
    });
    scope.close();
    root.finish();

    assertEquals(2, running.get().id());
    assertEquals(1, sink.edges.size());
    assertEdge(sink.edges.get(0), 1, 2, LogicalTaskSink.FORK);
    assertEquals(asList(2, 0), sink.idsOn(WORKER));
    List<TaskEvent> segments = sink.segmentsOf(2);
    assertEquals(1, segments.size());
    TaskEvent segment = segments.get(0);
    assertEquals(root.getSpanId(), segment.localRootSpanId);
    assertEquals(root.getSpanId(), segment.spanId);
    assertEquals(Work.class.getName(), segment.taskType);
    assertEquals("cpa-worker-", segment.poolId);
    assertEquals(WORKER, segment.thread);
    assertEquals(LogicalTaskSink.READY_KNOWN, segment.flags, "ready when it was submitted");
    assertTrue(segment.readyTicks < segment.startTicks);
    assertTrue(segment.startTicks < segment.endTicks);
  }

  @Test
  void nestedTaskPausesAndResumesTheOuterTask() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation outer = scopeManager.capture(scopeManager.currentContext());
    ContextContinuation stolen = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(outer, new Work());
    LogicalTasks.describe(stolen, new Work());

    runOnWorker(() -> {
      try (ContextScope ignored = outer.resume()) {
        try (ContextScope nested = stolen.resume()) {
          assertEquals(3, LogicalTasks.taskOf(scopeManager.currentContext()).id());
        }
        assertEquals(2, LogicalTasks.taskOf(scopeManager.currentContext()).id());
      }
    });
    scope.close();
    root.finish();

    assertEquals(asList(2, 3, 2, 0), sink.idsOn(WORKER));
    List<TaskEvent> outerSegments = sink.segmentsOf(2);
    List<TaskEvent> stolenSegments = sink.segmentsOf(3);
    assertEquals(2, outerSegments.size());
    assertEquals(1, stolenSegments.size());
    assertEquals(outerSegments.get(0).endTicks, stolenSegments.get(0).startTicks);
    assertEquals(stolenSegments.get(0).endTicks, outerSegments.get(1).startTicks);
  }

  @Test
  void inlineTaskKeepsItsOwnersSegmentOpen() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation owner = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(owner, new Work());

    runOnWorker(() -> {
      try (ContextScope ignored = owner.resume()) {
        ContextContinuation subtask = scopeManager.capture(scopeManager.currentContext());
        LogicalTasks.inline(subtask);
        try (ContextScope nested = subtask.resume()) {
          assertTrue(LogicalTasks.taskOf(scopeManager.currentContext()).isInline());
        }
      }
    });
    scope.close();
    root.finish();

    assertEquals(1, sink.segmentsOf(2).size(), "an inline subtask does not split its owner");
    assertEquals(asList(2, 2, 2, 0), sink.idsOn(WORKER));
  }

  @Test
  void inlineTaskOnAnotherThreadOpensNoSegment() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation owner = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(owner, new Work());
    AtomicReference<ContextContinuation> subtask = new AtomicReference<>();

    runOnWorker(() -> {
      try (ContextScope ignored = owner.resume()) {
        subtask.set(scopeManager.capture(scopeManager.currentContext()));
        LogicalTasks.inline(subtask.get());
      }
    });
    runOnWorker(OTHER_WORKER, () -> subtask.get().resume().close());
    scope.close();
    root.finish();

    assertEquals(1, sink.segmentsOf(2).size(), "stream subtasks cost no event per subtask");
    assertEquals(asList(2, 0), sink.idsOn(OTHER_WORKER), "its samples carry the owner's id");
  }

  @Test
  void dispatchActivationStampsReadinessAndOpensNoSegment() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation completer = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(completer, new Work());
    // held, like CompletableFuture stages, so that it can be activated more than once
    ContextContinuation stage = scopeManager.capture(scopeManager.currentContext()).hold();
    LogicalTasks.describe(stage, new Work());
    LogicalTasks.deferReady(stage);
    AtomicLong dispatchedAfter = new AtomicLong();

    runOnWorker(() -> {
      try (ContextScope ignored = completer.resume()) {
        dispatchedAfter.set(sink.ticks.get());
        try (ContextScope dispatch = LogicalTasks.resumeForDispatch(stage, true)) {
          assertTrue(LogicalTasks.taskOf(scopeManager.currentContext()).isInline());
        }
      }
    });
    runOnWorker(OTHER_WORKER, () -> stage.resume().close());
    stage.release();
    scope.close();
    root.finish();

    assertEquals(1, sink.segmentsOf(2).size(), "the dispatching task keeps its segment");
    List<TaskEvent> stageSegments = sink.segmentsOf(3);
    assertEquals(1, stageSegments.size(), "the stage runs only where its executor runs it");
    assertEquals(OTHER_WORKER, stageSegments.get(0).thread);
    long ready = stageSegments.get(0).readyTicks;
    assertEquals(LogicalTaskSink.READY_KNOWN, stageSegments.get(0).flags);
    assertTrue(ready > dispatchedAfter.get(), "ready " + ready + " is the dispatch time");
    assertTrue(ready < stageSegments.get(0).startTicks);
  }

  @Test
  void deferredTaskRunWithoutDispatchHasUnknownReadiness() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation stage = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(stage, new Work());
    LogicalTasks.deferReady(stage);

    runOnWorker(() -> stage.resume().close());
    scope.close();
    root.finish();

    List<TaskEvent> stageSegments = sink.segmentsOf(2);
    assertEquals(1, stageSegments.size());
    assertEquals(0, stageSegments.get(0).flags, "it waited on its inputs, not in a queue");
    assertEquals(0L, stageSegments.get(0).readyTicks);
  }

  @Test
  void segmentOpenWhenTheRootFinishesStillCloses() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());
    CountDownLatch resumed = new CountDownLatch(1);
    CountDownLatch rootFinished = new CountDownLatch(1);
    AtomicReference<Boolean> liveAfterRoot = new AtomicReference<>();

    Thread worker =
        new Thread(
            () -> {
              try (ContextScope ignored = continuation.resume()) {
                resumed.countDown();
                rootFinished.await();
                liveAfterRoot.set(LogicalTasks.hasLiveTraces());
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            },
            WORKER);
    worker.start();
    resumed.await();
    scope.close();
    root.finish();
    rootFinished.countDown();
    worker.join();

    assertFalse(liveAfterRoot.get(), "the unsampled fast path is open while the scope closes");
    assertEquals(1, sink.segmentsOf(2).size());
    assertEquals(asList(2, 0), sink.idsOn(WORKER), "the task id is still cleared");
  }

  @Test
  void workAfterTheRootFinishedOpensNoSegment() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());
    scope.close();
    root.finish();

    runOnWorker(() -> continuation.resume().close());

    assertFalse(LogicalTasks.hasLiveTraces());
    assertTrue(sink.segmentsOf(2).isEmpty(), "work past the root end is not on its path");
    assertTrue(sink.idsOn(WORKER).isEmpty());
  }

  @Test
  void childSpanScopesKeepTheTaskSegmentOpen() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());

    runOnWorker(() -> {
      try (ContextScope ignored = continuation.resume()) {
        AgentSpan child = tracer.buildSpan("test", "child.op").start();
        try (ContextScope childScope = tracer.activateSpan(child)) {
          assertEquals(2, LogicalTasks.taskOf(scopeManager.currentContext()).id());
        }
        child.finish();
      }
    });
    scope.close();
    root.finish();

    assertEquals(1, sink.segmentsOf(2).size());
  }

  @Test
  void newTraceInsideATaskDoesNotInheritTheTask() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());
    AtomicReference<LogicalTask> other = new AtomicReference<>();

    runOnWorker(() -> {
      try (ContextScope ignored = continuation.resume()) {
        AgentSpan otherRoot = tracer.buildSpan("test", "other.op").ignoreActiveSpan().start();
        try (ContextScope otherScope = tracer.activateSpan(otherRoot)) {
          other.set(LogicalTasks.taskOf(scopeManager.currentContext()));
        }
        otherRoot.finish();
      }
    });
    scope.close();
    root.finish();

    assertEquals(LogicalTraceState.ROOT_TASK_ID, other.get().id());
    assertEquals(asList(2, 1, 2, 0), sink.idsOn(WORKER));
    assertEquals(2, sink.segmentsOf(2).size(), "the other trace pauses the task");
    TaskEvent otherRootSegment = null;
    for (TaskEvent event : sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID)) {
      if (event.thread.equals(WORKER)) {
        assertNull(otherRootSegment, "one segment of the other root");
        otherRootSegment = event;
      }
    }
    assertNotNull(otherRootSegment);
    assertTrue(otherRootSegment.localRootSpanId != root.getSpanId(), "it is the other trace's");
  }

  @Test
  void undescribedTaskIsNamedAfterItsSpan() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    assertTrue(sink.edges.isEmpty(), "the FORK edge waits until the task is named");

    runOnWorker(() -> continuation.resume().close());
    scope.close();
    root.finish();

    assertEquals(1, sink.edges.size());
    assertEdge(sink.edges.get(0), 1, 2, LogicalTaskSink.FORK);
    assertEquals("root.op", sink.segmentsOf(2).get(0).taskType);
  }

  @Test
  void releasedContinuationEmitsOnlyItsForkEdge() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());

    continuation.release();
    scope.close();
    root.finish();

    assertEquals(1, sink.edges.size());
    assertTrue(sink.segmentsOf(2).isEmpty());
    assertEquals(asList(1, 0), sink.idsOn(Thread.currentThread()));
  }

  @Test
  void swapEndsTheSegmentAndRestoresTheTaskId() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());

    runOnWorker(() -> {
      try (ContextScope ignored = continuation.resume()) {
        ContextHandle saved = scopeManager.swap(Context.root());
        assertNull(LogicalTasks.taskOf(scopeManager.currentContext()));
        scopeManager.swap(saved);
      }
    });
    scope.close();
    root.finish();

    assertEquals(asList(2, 0, 2, 0), sink.idsOn(WORKER));
    assertEquals(2, sink.segmentsOf(2).size());
  }

  @Test
  void unmountEndsTheSegmentAndMountResumesIt() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());

    runOnWorker(() -> {
      try (ContextScope ignored = continuation.resume()) {
        LogicalTasks.onUnmount();
        assertEquals(1, sink.segmentsOf(2).size());
        LogicalTasks.onMount();
      }
    });
    scope.close();
    root.finish();

    assertEquals(asList(2, 0, 2, 0), sink.idsOn(WORKER));
    assertEquals(2, sink.segmentsOf(2).size());
  }

  @Test
  void threadCountsForTheSampledTaskGateOnlyWhileItsTopRunsASampledTask() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    assertFalse(scopeManager.scopeStack().countsAsSampledThread());
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());
    assertTrue(scopeManager.scopeStack().countsAsSampledThread());
    assertTrue(LogicalTasks.mayRunSampledTask());

    runOnWorker(() -> {
      assertFalse(LogicalTasks.mayRunSampledTask(), "a live trace elsewhere does not count here");
      try (ContextScope ignored = continuation.resume()) {
        ScopeStack stack = scopeManager.scopeStack();
        assertTrue(stack.countsAsSampledThread());
        ContextHandle saved = scopeManager.swap(Context.root());
        assertFalse(stack.countsAsSampledThread(), "a swapped-out stack stops counting");
        assertFalse(LogicalTasks.mayRunSampledTask());
        scopeManager.swap(saved);
        assertTrue(LogicalTasks.mayRunSampledTask());
        LogicalTasks.onUnmount();
        assertFalse(LogicalTasks.mayRunSampledTask(), "an unmounted thread stops counting");
        LogicalTasks.onMount();
        assertTrue(LogicalTasks.mayRunSampledTask());
      }
      assertFalse(scopeManager.scopeStack().countsAsSampledThread());
      assertFalse(LogicalTasks.mayRunSampledTask());
    });
    scope.close();
    assertFalse(scopeManager.scopeStack().countsAsSampledThread());
    assertFalse(LogicalTasks.mayRunSampledTask());
    root.finish();
  }

  @Test
  @WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "0")
  void unsampledTraceDoesNotCountForTheSampledTaskGate() throws Exception {
    AgentSpan sampled = startSampledRootOnAnotherThread();
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    try (ContextScope ignored = tracer.activateSpan(root)) {
      assertTrue(LogicalTasks.hasLiveTraces(), "a sampled trace is live elsewhere");
      assertFalse(scopeManager.scopeStack().countsAsSampledThread());
      assertFalse(LogicalTasks.mayRunSampledTask());
    } finally {
      root.finish();
      sampled.finish();
    }
  }

  @Test
  void rootFinishedByAForkedTaskGetsASinkEdgeFromThatTask() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation task = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(task, new Work());
    scope.close();

    runOnWorker(() -> {
      try (ContextScope ignored = task.resume()) {
        root.finish();
      }
    });

    List<long[]> sinkEdges = sink.edgesInto(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(1, sinkEdges.size());
    assertEdge(sinkEdges.get(0), 2, LogicalTraceState.ROOT_TASK_ID, LogicalTaskSink.COMPLETE);
    TaskEvent anchor = sink.anchors().get(0);
    assertTrue(sinkEdges.get(0)[4] >= anchor.endTicks, "stamped when the root finished");
    assertTrue(anchor.endTicks < sink.segmentsOf(2).get(0).endTicks, "inside the task");
  }

  @Test
  void rootFinishedByAnInlineCallbackCreditsTheTaskThatRanIt() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation stage = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(stage, new Work());
    // a whenComplete callback on the stage's pending future: it waits on its input
    ContextContinuation callback = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(callback, new Work());
    LogicalTasks.deferReady(callback);
    scope.close();

    runOnWorker(() -> {
      try (ContextScope ignored = stage.resume()) {
        try (ContextScope nested = callback.resume()) {
          assertEquals(3, LogicalTasks.taskOf(scopeManager.currentContext()).id());
          root.finish();
        }
      }
    });

    List<long[]> sinkEdges = sink.edgesInto(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(1, sinkEdges.size());
    assertEdge(sinkEdges.get(0), 2, LogicalTraceState.ROOT_TASK_ID, LogicalTaskSink.COMPLETE);
    assertEquals(2, sink.segmentsOf(2).size(), "the callback still splits the stage");
  }

  @Test
  void rootFinishedByATaskWithKnownReadinessNestedInAnotherCreditsItself() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation outer = scopeManager.capture(scopeManager.currentContext());
    ContextContinuation stolen = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(outer, new Work());
    LogicalTasks.describe(stolen, new Work());
    scope.close();

    runOnWorker(() -> {
      try (ContextScope ignored = outer.resume()) {
        try (ContextScope nested = stolen.resume()) {
          root.finish();
        }
      }
    });

    List<long[]> sinkEdges = sink.edgesInto(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(1, sinkEdges.size());
    assertEdge(sinkEdges.get(0), 3, LogicalTraceState.ROOT_TASK_ID, LogicalTaskSink.COMPLETE);
  }

  @Test
  void rootFinishedUnderAnInlineTaskCreditsTheTaskWhoseSegmentIsOpen() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation owner = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(owner, new Work());
    scope.close();

    runOnWorker(() -> {
      try (ContextScope ignored = owner.resume()) {
        ContextContinuation subtask = scopeManager.capture(scopeManager.currentContext());
        LogicalTasks.inline(subtask);
        try (ContextScope nested = subtask.resume()) {
          root.finish();
        }
      }
    });

    List<long[]> sinkEdges = sink.edgesInto(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(1, sinkEdges.size());
    assertEdge(sinkEdges.get(0), 2, LogicalTraceState.ROOT_TASK_ID, LogicalTaskSink.COMPLETE);
  }

  @Test
  void rootFinishedOnItsOwnThreadHasNoSinkEdge() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation nested = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(nested, new Work());
    // an inline callback that the root ran itself resolves to the root
    ContextContinuation callback = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(callback, new Work());
    LogicalTasks.deferReady(callback);

    nested.resume().close();
    try (ContextScope ignored = callback.resume()) {
      root.finish();
    }
    scope.close();

    assertEquals(1, sink.anchors().size());
    assertTrue(sink.edgesInto(LogicalTraceState.ROOT_TASK_ID).isEmpty());
    assertEquals(2, sink.edges.size(), "the two FORK edges only");
  }

  @Test
  @WithConfig(key = PROFILING_CPA_BUDGET, value = "4")
  void sinkEdgeIsEmittedWithTheAnchorOnceTheBudgetIsSpent() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation task = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(task, new Work());
    List<ContextContinuation> others = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      others.add(scopeManager.capture(scopeManager.currentContext()));
      LogicalTasks.describe(others.get(i), new Work());
    }
    scope.close();

    runOnWorker(() -> {
      try (ContextScope ignored = task.resume()) {
        root.finish();
      }
    });
    others.forEach(ContextContinuation::release);

    assertEquals(3, sink.edgesOfKind(LogicalTaskSink.FORK), "the forks spent the budget");
    assertTrue(sink.segmentsOf(2).isEmpty(), "regular events are dropped");
    List<long[]> sinkEdges = sink.edgesInto(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(1, sinkEdges.size());
    assertEdge(sinkEdges.get(0), 2, LogicalTraceState.ROOT_TASK_ID, LogicalTaskSink.COMPLETE);
    assertEquals(1, sink.anchors().size());
  }

  @Test
  void blockingWaitEndsTheSegmentAndReopensItOnReturn() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);

    LogicalTask waiting = LogicalTasks.beginWait();
    assertNotNull(waiting);
    assertEquals(LogicalTraceState.ROOT_TASK_ID, waiting.id());
    assertNull(LogicalTasks.beginWait(), "a nested wait ends nothing");
    long parked = sink.ticks.incrementAndGet();
    LogicalTasks.endWait(waiting);
    scope.close();
    root.finish();

    List<TaskEvent> segments = sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(2, segments.size());
    assertTrue(segments.get(0).endTicks < parked, "ended before the thread parked");
    assertTrue(segments.get(1).startTicks > parked, "reopened after the wait");
    assertEquals(
        asList(1, 1, 0), sink.idsOn(Thread.currentThread()), "the id is kept while it waits");
  }

  @Test
  void taskRunDuringAWaitDoesNotReopenTheWaitingSegment() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation helped = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(helped, new Work());

    LogicalTask waiting = LogicalTasks.beginWait();
    helped.resume().close(); // e.g. a pool worker that runs another task while it waits
    long beforeWake = sink.ticks.incrementAndGet();
    LogicalTasks.endWait(waiting);
    scope.close();
    root.finish();

    List<TaskEvent> segments = sink.segmentsOf(LogicalTraceState.ROOT_TASK_ID);
    assertEquals(2, segments.size());
    assertTrue(segments.get(1).startTicks > beforeWake, "no root segment while it waits");
    assertEquals(1, sink.segmentsOf(2).size());
  }

  @Test
  void waitWithoutAnOpenSegmentEndsNothing() throws Exception {
    AtomicReference<Object> waiting = new AtomicReference<>(new Object());
    AgentSpan root = tracer.buildSpan("test", "root.op").start();

    runOnWorker(() -> waiting.set(LogicalTasks.beginWait()));
    root.finish();

    assertNull(waiting.get(), "a thread outside the trace has no segment to end");
    assertTrue(sink.idsOn(WORKER).isEmpty(), "and makes no profiler call");
  }

  @Test
  @WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "0")
  void unsampledTraceEmitsNothing() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());

    runOnWorker(() -> continuation.resume().close());
    assertNull(LogicalTasks.beginWait(), "an unsampled task has no segment to end");
    scope.close();
    root.finish();

    assertFalse(continuation instanceof LogicalTask.Holder);
    assertNull(LogicalTasks.traceOf(root));
    assertTrue(sink.edges.isEmpty());
    assertTrue(sink.tasks.isEmpty());
    assertTrue(sink.ids.isEmpty(), "no profiler call on the unsampled path");
  }

  @Test
  @WithConfig(key = PROFILING_CPA_BUDGET, value = "4")
  void exhaustedBudgetRunsNewChildrenInline() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    List<ContextContinuation> recorded = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      recorded.add(scopeManager.capture(scopeManager.currentContext()));
      LogicalTasks.describe(recorded.get(i), new Work());
    }
    ContextContinuation overBudget = scopeManager.capture(scopeManager.currentContext());

    runOnWorker(() -> overBudget.resume().close());
    recorded.forEach(ContextContinuation::release);
    scope.close();
    root.finish();

    assertEquals(3, sink.edges.size());
    assertFalse(overBudget instanceof LogicalTask.Holder, "no child once the budget is spent");
    assertEquals(asList(1, 0), sink.idsOn(WORKER), "it runs under the root task");
    assertEquals(1, sink.tasks.size(), "root segments are dropped, the reserved anchor is not");
    assertEquals(LogicalTraceState.ROOT_TASK_ID, sink.tasks.get(0).taskId);
    assertEquals(LogicalTaskSink.ANCHOR | LogicalTaskSink.READY_KNOWN, sink.tasks.get(0).flags);
  }

  @Test
  @WithConfig(key = PROFILING_CPA_TTL, value = "0")
  void expiredTraceForksNoTask() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());

    continuation.release();
    scope.close();
    root.finish();

    assertNotNull(LogicalTasks.traceOf(root));
    assertFalse(continuation instanceof LogicalTask.Holder);
    assertTrue(sink.edges.isEmpty());
    assertTrue(sink.tasks.isEmpty());
  }

  @Test
  @WithConfig(key = PROFILING_CPA_TTL, value = "1")
  void neverFinishedRootStopsCountingAfterItsTtl() throws Exception {
    AgentSpan leaked = tracer.buildSpan("test", "metrics.report").start();
    tracer.activateSpan(leaked).close(); // its scope closes, the span itself never finishes
    assertTrue(LogicalTasks.hasLiveTraces());

    awaitNoLiveTraces();

    leaked.finish();
    assertTrue(sink.anchors().isEmpty(), "a root finished past its TTL emits no anchor");
    AgentSpan next = tracer.buildSpan("test", "root.op").start();
    assertTrue(LogicalTasks.hasLiveTraces(), "the late finish did not uncount a trace twice");
    next.finish();
    assertFalse(LogicalTasks.hasLiveTraces());
  }

  @Test
  @WithConfig(key = PROFILING_CPA_TTL, value = "1")
  void leakedRootDoesNotKeepTheSampledTaskGateOnForAThreadRunningItsTask() throws Exception {
    AgentSpan leaked = tracer.buildSpan("test", "metrics.report").start();
    ContextContinuation continuation;
    try (ContextScope ignored = tracer.activateSpan(leaked)) {
      continuation = scopeManager.capture(scopeManager.currentContext());
      LogicalTasks.describe(continuation, new Work());
    }
    CountDownLatch running = new CountDownLatch(1);
    CountDownLatch expired = new CountDownLatch(1);
    CountDownLatch checked = new CountDownLatch(1);
    CountDownLatch otherLive = new CountDownLatch(1);
    Map<String, Boolean> seen = new ConcurrentHashMap<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread worker =
        new Thread(
            () -> {
              try (ContextScope ignored = continuation.resume()) {
                seen.put("gateWhileLive", LogicalTasks.mayRunSampledTask());
                running.countDown();
                expired.await();
                seen.put("gateAfterTtl", LogicalTasks.mayRunSampledTask());
                checked.countDown();
                otherLive.await(); // another sampled trace keeps the global gate on
                AgentSpan child = tracer.buildSpan("test", "child.op").start();
                try (ContextScope pushed = tracer.activateSpan(child)) {
                  seen.put("countsAfterPush", scopeManager.scopeStack().countsAsSampledThread());
                }
                ContextHandle saved = scopeManager.swap(Context.root());
                scopeManager.swap(saved);
                seen.put("countsAfterSwap", scopeManager.scopeStack().countsAsSampledThread());
                seen.put("gateAfterSwap", LogicalTasks.mayRunSampledTask());
                child.finish();
              } catch (Throwable t) {
                failure.set(t);
                running.countDown();
                checked.countDown();
              }
            },
            WORKER);
    worker.start();
    running.await();
    awaitNoLiveTraces();
    expired.countDown();
    checked.await();
    AgentSpan other = startSampledRootOnAnotherThread();
    otherLive.countDown();
    worker.join();
    other.finish();
    leaked.finish();

    assertNull(failure.get());
    assertTrue(seen.get("gateWhileLive"));
    assertFalse(seen.get("gateAfterTtl"), "the expired trace no longer holds the gate on");
    assertFalse(seen.get("countsAfterPush"), "a push stops counting the expired trace's task");
    assertFalse(seen.get("countsAfterSwap"), "a swap back does not count it again");
    assertFalse(seen.get("gateAfterSwap"));
    assertTrue(sink.segmentsOf(2).isEmpty(), "the expired task's segment is dropped");
  }

  @Test
  void closingTheTracerUninstallsItsEngine() {
    assertNotNull(LogicalTasks.active());
    assertInstanceOf(LogicalTask.Holder.class, captureUnderRoot());

    tracer.close();

    assertNull(LogicalTasks.active());
  }

  private ContextContinuation captureUnderRoot() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    try (ContextScope ignored = tracer.activateSpan(root)) {
      return scopeManager.capture(scopeManager.currentContext());
    } finally {
      root.finish(); // keeps no trace live for the tests of the unsampled fast path
    }
  }

  /** Samples a root on another engine of the same JVM, whose trace stays live until finished. */
  private AgentSpan startSampledRootOnAnotherThread() throws Exception {
    LogicalTasks other = new LogicalTasks(sink, 1.0, 2000, SECONDS.toNanos(60));
    LogicalTasks current = LogicalTasks.active();
    AtomicReference<AgentSpan> span = new AtomicReference<>();
    LogicalTasks.install(other);
    try {
      runOnWorker(() -> span.set(tracer.buildSpan("test", "sampled.op").start()));
    } finally {
      LogicalTasks.install(current);
    }
    assertNotNull(LogicalTasks.traceOf(span.get()));
    return span.get();
  }

  /** Waits for the tracer's sweep to end every sampled trace; a sweep runs once per second. */
  private static void awaitNoLiveTraces() throws InterruptedException {
    long deadline = System.nanoTime() + SECONDS.toNanos(10);
    while (LogicalTasks.hasLiveTraces()) {
      assertTrue(System.nanoTime() < deadline, "a sampled trace stayed live past its TTL");
      Thread.sleep(20);
    }
  }

  private static void runOnWorker(Runnable body) throws Exception {
    runOnWorker(WORKER, body);
  }

  private static void runOnWorker(String name, Runnable body) throws Exception {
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
            name);
    worker.start();
    worker.join();
    if (failure.get() != null) {
      throw new AssertionError("worker failed", failure.get());
    }
  }

  private static void assertEdge(long[] edge, int from, int to, byte kind) {
    assertEquals(from, edge[1]);
    assertEquals(to, edge[2]);
    assertEquals(kind, edge[3]);
  }

  static final class Work implements Runnable {
    @Override
    public void run() {}
  }

  static final class TaskEvent {
    final String thread = Thread.currentThread().getName();
    final long localRootSpanId;
    final long spanId;
    final int taskId;
    final String taskType;
    final String poolId;
    final long readyTicks;
    final long startTicks;
    final long endTicks;
    final byte flags;

    TaskEvent(
        long localRootSpanId,
        long spanId,
        int taskId,
        String taskType,
        String poolId,
        long readyTicks,
        long startTicks,
        long endTicks,
        byte flags) {
      this.localRootSpanId = localRootSpanId;
      this.spanId = spanId;
      this.taskId = taskId;
      this.taskType = taskType;
      this.poolId = poolId;
      this.readyTicks = readyTicks;
      this.startTicks = startTicks;
      this.endTicks = endTicks;
      this.flags = flags;
    }
  }

  /** Thread-safe recorder; ticks increase on every read. */
  static final class RecordingSink implements LogicalTaskSink {
    final AtomicLong ticks = new AtomicLong(1000);
    final List<TaskEvent> tasks = new ArrayList<>();
    final List<long[]> edges = new ArrayList<>();
    final Map<String, List<Integer>> ids = new ConcurrentHashMap<>();
    // whether an edge keeps the tick it is written with, as ddprof does; else it is stamped at
    // write
    volatile boolean edgeTicks = true;

    @Override
    public long currentTicks() {
      return ticks.incrementAndGet();
    }

    @Override
    public void setCurrentTaskId(int taskId) {
      ids.computeIfAbsent(Thread.currentThread().getName(), k -> new ArrayList<>()).add(taskId);
    }

    @Override
    public synchronized void recordLogicalTask(
        long localRootSpanId,
        long spanId,
        int taskId,
        String taskType,
        String poolId,
        long readyTicks,
        long startTicks,
        long endTicks,
        byte flags) {
      tasks.add(
          new TaskEvent(
              localRootSpanId,
              spanId,
              taskId,
              taskType,
              poolId,
              readyTicks,
              startTicks,
              endTicks,
              flags));
    }

    @Override
    public synchronized void recordLogicalEdge(
        long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
      // the last tick read stamps the edge: the native side stamps it at the call
      edges.add(new long[] {localRootSpanId, fromTaskId, toTaskId, kind, ticks.get()});
    }

    @Override
    public synchronized void recordLogicalEdge(
        long localRootSpanId, int fromTaskId, int toTaskId, byte kind, long edgeTick) {
      if (edgeTicks) {
        edges.add(new long[] {localRootSpanId, fromTaskId, toTaskId, kind, edgeTick});
      } else {
        recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind);
      }
    }

    @Override
    public boolean supportsEdgeTicks() {
      return edgeTicks;
    }

    synchronized List<long[]> edgesInto(int taskId) {
      List<long[]> into = new ArrayList<>();
      for (long[] edge : edges) {
        if (edge[2] == taskId && edge[3] != LogicalTaskSink.FORK) {
          into.add(edge);
        }
      }
      return into;
    }

    List<Integer> idsOn(Thread thread) {
      return idsOn(thread.getName());
    }

    List<Integer> idsOn(String thread) {
      List<Integer> recorded = ids.get(thread);
      return recorded != null ? recorded : emptyList();
    }

    /** Returns the active segments of {@code taskId}, without the root anchors. */
    synchronized List<TaskEvent> segmentsOf(int taskId) {
      List<TaskEvent> segments = new ArrayList<>();
      for (TaskEvent event : tasks) {
        if (event.taskId == taskId && (event.flags & LogicalTaskSink.ANCHOR) == 0) {
          segments.add(event);
        }
      }
      return segments;
    }

    synchronized int edgesOfKind(byte kind) {
      int count = 0;
      for (long[] edge : edges) {
        if (edge[3] == kind) {
          count++;
        }
      }
      return count;
    }

    synchronized List<TaskEvent> anchors() {
      List<TaskEvent> anchors = new ArrayList<>();
      for (TaskEvent event : tasks) {
        if ((event.flags & LogicalTaskSink.ANCHOR) != 0) {
          anchors.add(event);
        }
      }
      return anchors;
    }
  }

  static final class SinkIntegration implements ProfilingContextIntegration {
    private final LogicalTaskSink sink;

    SinkIntegration(LogicalTaskSink sink) {
      this.sink = sink;
    }

    @Override
    public LogicalTaskSink logicalTaskSink() {
      return sink;
    }

    @Override
    public String name() {
      return "cpa-test";
    }

    @Override
    public void onRootSpanFinished(AgentSpan rootSpan, EndpointTracker tracker) {}

    @Override
    public EndpointTracker onRootSpanStarted(AgentSpan rootSpan) {
      return EndpointTracker.NO_OP;
    }

    @Override
    public Timing start(TimerType type) {
      return Timing.NoOp.INSTANCE;
    }
  }
}
