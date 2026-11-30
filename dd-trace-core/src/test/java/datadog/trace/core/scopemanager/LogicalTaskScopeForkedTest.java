package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_BUDGET;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_TTL;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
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
  void rootTaskIsAnchoredAtRootSpanFinish() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    assertEquals(asList(1), sink.idsOn(Thread.currentThread()));

    scope.close();
    root.finish();

    assertEquals(asList(1, 0), sink.idsOn(Thread.currentThread()));
    assertTrue(sink.edges.isEmpty());
    assertEquals(1, sink.tasks.size());
    TaskEvent anchor = sink.tasks.get(0);
    assertEquals(root.getSpanId(), anchor.localRootSpanId);
    assertEquals(root.getSpanId(), anchor.spanId);
    assertEquals(LogicalTraceState.ROOT_TASK_ID, anchor.taskId);
    assertEquals("root.op", anchor.taskType);
    assertEquals(anchor.startTicks, anchor.readyTicks);
    assertTrue(anchor.endTicks > anchor.startTicks);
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
    assertTrue(ready > dispatchedAfter.get(), "ready " + ready + " is the dispatch time");
    assertTrue(ready < stageSegments.get(0).startTicks);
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
    assertFalse(other.get().ownsSegments());
    assertEquals(asList(2, 1, 2, 0), sink.idsOn(WORKER));
    assertEquals(2, sink.segmentsOf(2).size(), "the other trace pauses the task");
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
  @WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "0")
  void unsampledTraceEmitsNothing() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation continuation = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(continuation, new Work());

    runOnWorker(() -> continuation.resume().close());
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
    assertEquals(1, sink.tasks.size(), "only the reserved root anchor");
    assertEquals(LogicalTraceState.ROOT_TASK_ID, sink.tasks.get(0).taskId);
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

    TaskEvent(
        long localRootSpanId,
        long spanId,
        int taskId,
        String taskType,
        String poolId,
        long readyTicks,
        long startTicks,
        long endTicks) {
      this.localRootSpanId = localRootSpanId;
      this.spanId = spanId;
      this.taskId = taskId;
      this.taskType = taskType;
      this.poolId = poolId;
      this.readyTicks = readyTicks;
      this.startTicks = startTicks;
      this.endTicks = endTicks;
    }
  }

  /** Thread-safe recorder; ticks increase on every read. */
  static final class RecordingSink implements LogicalTaskSink {
    final AtomicLong ticks = new AtomicLong(1000);
    final List<TaskEvent> tasks = new ArrayList<>();
    final List<long[]> edges = new ArrayList<>();
    final Map<String, List<Integer>> ids = new ConcurrentHashMap<>();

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
        long endTicks) {
      tasks.add(
          new TaskEvent(
              localRootSpanId, spanId, taskId, taskType, poolId, readyTicks, startTicks, endTicks));
    }

    @Override
    public synchronized void recordLogicalEdge(
        long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
      edges.add(new long[] {localRootSpanId, fromTaskId, toTaskId, kind});
    }

    List<Integer> idsOn(Thread thread) {
      return idsOn(thread.getName());
    }

    List<Integer> idsOn(String thread) {
      List<Integer> recorded = ids.get(thread);
      return recorded != null ? recorded : emptyList();
    }

    synchronized List<TaskEvent> segmentsOf(int taskId) {
      List<TaskEvent> segments = new ArrayList<>();
      for (TaskEvent event : tasks) {
        if (event.taskId == taskId) {
          segments.add(event);
        }
      }
      return segments;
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
