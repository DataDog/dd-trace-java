package datadog.trace.bootstrap.instrumentation.api;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_TTL_DEFAULT;
import static datadog.trace.bootstrap.instrumentation.api.InternalContextKeys.SPAN_KEY;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextScope;
import java.util.concurrent.ForkJoinTask;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class LogicalTasksTest {
  private static final long TTL = SECONDS.toNanos(60);
  private static final long LRS = 42L;

  private static final byte ANCHOR_FLAGS =
      (byte) (LogicalTaskSink.ANCHOR | LogicalTaskSink.READY_KNOWN);

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();

  private LogicalTasks engine(double rate, int budget) {
    return new LogicalTasks(sink, rate, budget, TTL);
  }

  private LogicalTraceState trace(int budget) {
    return new LogicalTraceState(sink, LRS, System.nanoTime() + TTL, budget, 10L);
  }

  @Test
  void sampleRootAppliesTheSampleRate() {
    LogicalTasks engine = engine(0.25, 2000);
    long now = System.nanoTime();

    assertNull(engine.sampleRoot(LRS, 0.25, now));
    assertNull(engine.sampleRoot(LRS, 0.9, now));
    LogicalTraceState state = engine.sampleRoot(LRS, 0.1, now);

    assertNotNull(state);
    assertEquals(LRS, state.localRootSpanId);
    assertEquals(now + TTL, state.deadlineNanos);
    assertEquals(LogicalTraceState.ROOT_TASK_ID, state.rootTask().id());
  }

  @Test
  void requestRunningNinetySecondsKeepsItsAnchorUnderTheDefaultTtl() {
    LogicalTasks engine =
        new LogicalTasks(sink, 1.0, 2000, SECONDS.toNanos(PROFILING_CPA_TTL_DEFAULT));
    long rootStart = System.nanoTime() - SECONDS.toNanos(90);
    LogicalTraceState state = engine.sampleRoot(LRS, 0.0, rootStart);
    assertNotNull(state);

    LogicalTasks.sweep(System.nanoTime());

    assertFalse(state.liveTrace.isEnded(), "the sweep keeps an unfinished, reachable root");
    assertFalse(state.isExpired());
    assertTrue(state.tryEmit(), "events of a 90 s request are still recorded");
    assertTrue(state.emitRoot(7L, "root.op", 0, 50L), "the anchor of a 90 s request is emitted");
    assertEquals(1, sink.tasks.size());
    assertEquals((Object) ANCHOR_FLAGS, sink.tasks.get(0)[8]);
  }

  @Test
  void sampleRootCapsNewTracesPerSecond() {
    long now = System.nanoTime(); // the window starts at construction, not before this
    LogicalTasks engine = engine(1.0, 2000);
    for (int i = 0; i < LogicalTasks.MAX_TRACES_PER_SECOND; i++) {
      assertNotNull(engine.sampleRoot(i, 0.0, now), "trace " + i + " is under the cap");
    }

    assertNull(engine.sampleRoot(99, 0.0, now + SECONDS.toNanos(1) - 1));
    assertNotNull(engine.sampleRoot(100, 0.0, now + SECONDS.toNanos(2)), "a new window opens");
  }

  @Test
  void budgetStopsRegularEventsButKeepsTheRootAnchor() {
    LogicalTraceState state = trace(3);

    assertTrue(state.tryEmit());
    assertTrue(state.tryEmit());
    assertFalse(state.tryEmit(), "the last slot is reserved for the root anchor");
    assertFalse(state.isLive());

    assertTrue(state.emitRoot(7L, "root.op", 0, 50L));
    assertFalse(state.emitRoot(7L, "root.op", 0, 60L), "the root anchor is emitted once");
    assertEquals(1, sink.tasks.size());
    assertArrayEquals(
        new Object[] {LRS, 7L, 1, "root.op", "", 10L, 10L, 50L, ANCHOR_FLAGS}, sink.tasks.get(0));
  }

  @Test
  void rootSegmentsSpendTheBudgetAndTheAnchorStillCloses() {
    LogicalTraceState state = trace(3);
    LogicalTask root = state.rootTask();
    root.claimPool("http-");

    root.emitSegment(7L, 20L, 30L);
    root.emitSegment(7L, 40L, 50L);
    root.emitSegment(7L, 60L, 70L);
    assertTrue(state.emitRoot(7L, "root.op", 0, 80L));

    assertEquals(
        3, sink.tasks.size(), "the third segment is dropped: the last slot is the anchor's");
    assertArrayEquals(
        new Object[] {LRS, 7L, 1, "", "http-", 10L, 20L, 30L, LogicalTaskSink.READY_KNOWN},
        sink.tasks.get(0));
    assertArrayEquals(
        new Object[] {LRS, 7L, 1, "", "http-", 10L, 40L, 50L, LogicalTaskSink.READY_KNOWN},
        sink.tasks.get(1));
    assertArrayEquals(
        new Object[] {LRS, 7L, 1, "root.op", "", 10L, 10L, 80L, ANCHOR_FLAGS}, sink.tasks.get(2));
  }

  @Test
  void expiredTraceEmitsNothing() {
    LogicalTraceState state = new LogicalTraceState(sink, LRS, System.nanoTime() - 1, 2000, 10L);

    assertFalse(state.isLive());
    assertFalse(state.tryEmit());
    assertFalse(state.emitRoot(7L, "root.op", 0, 50L));
    state.rootTask().emitSegment(7L, 20L, 30L);
    LogicalTask child = LogicalTask.pendingChild(state.rootTask(), 11L);
    child.resolve("op");

    assertTrue(child.isInline());
    assertEquals(LogicalTraceState.ROOT_TASK_ID, child.id());
    assertTrue(sink.tasks.isEmpty());
    assertTrue(sink.edges.isEmpty());
  }

  @Test
  void liveTracesCountSampledTracesUntilTheirRootFinishes() {
    int before = LogicalTasks.liveTraces();
    LogicalTraceState live = trace(2000);
    LogicalTraceState expired = new LogicalTraceState(sink, LRS, System.nanoTime() - 1, 2000, 10L);
    assertEquals(before + 2, LogicalTasks.liveTraces());

    assertTrue(live.emitRoot(7L, "root.op", 0, 50L));
    assertFalse(live.emitRoot(7L, "root.op", 0, 60L));
    assertEquals(before + 1, LogicalTasks.liveTraces(), "a root finishes once");
    assertFalse(expired.emitRoot(7L, "root.op", 0, 50L));
    assertEquals(before, LogicalTasks.liveTraces(), "an expired trace finishes too");
    assertFalse(LogicalTasks.hasLiveTraces(), "the gate stays shut while CPA is not configured");
  }

  @Test
  void readinessIsCaptureTimeUntilDeferredOrStamped() {
    LogicalTraceState state = trace(2000);
    LogicalTask child = LogicalTask.pendingChild(state.rootTask(), 11L);
    child.resolve("op");

    child.emitSegment(7L, 20L, 30L);
    child.deferReady();
    child.emitSegment(7L, 40L, 50L);
    child.markReady();
    long stamped = sink.ticks.get();
    child.emitSegment(7L, 60L, 70L);

    assertEquals(11L, sink.tasks.get(0)[5]);
    assertEquals(LogicalTaskSink.READY_KNOWN, sink.tasks.get(0)[8], "capture time is known");
    assertEquals(0L, sink.tasks.get(1)[5], "a deferred task's readiness is unknown");
    assertEquals((byte) 0, sink.tasks.get(1)[8]);
    assertEquals(stamped, sink.tasks.get(2)[5], "stamped from the sink's clock");
    assertEquals(LogicalTaskSink.READY_KNOWN, sink.tasks.get(2)[8]);
  }

  @Test
  void dispatchViewRunsInlineUnderTheTasksParent() {
    LogicalTraceState state = trace(2000);
    LogicalTask parent = LogicalTask.pendingChild(state.rootTask(), 11L);
    parent.resolve("parent");
    LogicalTask child = LogicalTask.pendingChild(parent, 12L);
    child.resolve("child");

    LogicalTask view = child.dispatchView();

    assertTrue(view.isInline());
    assertEquals(parent.id(), view.id());
    assertFalse(view.ownsSegments());
  }

  @Test
  void describeMintsTheChildAndRecordsItsForkEdge() {
    LogicalTraceState state = trace(2000);
    LogicalTask child = LogicalTask.pendingChild(state.rootTask(), 11L);
    assertEquals(0, child.id(), "a pending task has no id yet");

    child.describe(LogicalTasksTest.class);
    child.describe(String.class);
    child.resolve("ignored");

    assertEquals(2, child.id());
    assertTrue(child.ownsSegments());
    assertEquals(LogicalTasksTest.class.getName(), child.taskType());
    assertEquals(1, sink.edges.size());
    assertArrayEquals(new long[] {LRS, 1, 2, LogicalTaskSink.FORK}, sink.edges.get(0));
  }

  @Test
  void resolveNamesAnUndescribedTaskAfterTheFallback() {
    LogicalTraceState state = trace(2000);
    LogicalTask child = LogicalTask.pendingChild(state.rootTask(), 11L);

    child.resolve("span.operation");

    assertEquals(2, child.id());
    assertEquals("span.operation", child.taskType());
  }

  @Test
  void streamSubtasksRunInlineUnderTheirParent() throws Exception {
    LogicalTraceState state = trace(2000);
    LogicalTask parent = LogicalTask.pendingChild(state.rootTask(), 11L);
    parent.resolve("parent");
    LogicalTask subtask = LogicalTask.pendingChild(parent, 12L);

    subtask.describe(Class.forName("java.util.stream.ForEachOps$ForEachTask"));

    assertTrue(subtask.isInline());
    assertEquals(parent.id(), subtask.id());
    assertSame(parent, subtask.recorded());
    assertFalse(subtask.ownsSegments());
    assertEquals(1, sink.edges.size(), "only the parent's FORK edge is recorded");
    subtask.emitSegment(5L, 20L, 30L);
    assertTrue(sink.tasks.isEmpty());
  }

  @Test
  void onlyForkJoinTasksOfStreamsRunInline() throws Exception {
    assertTrue(LogicalTasks.runsInline(Class.forName("java.util.stream.ForEachOps$ForEachTask")));
    assertFalse(LogicalTasks.runsInline(Class.forName("java.util.stream.Collectors")));
    assertFalse(
        LogicalTasks.runsInline(
            Class.forName("java.util.concurrent.CompletableFuture$AsyncSupply")));
    assertFalse(LogicalTasks.runsInline(TestForkJoinTask.class));
  }

  @Test
  void childrenBeyondTheCapShareOneSummaryTask() {
    LogicalTraceState state = trace(10_000);
    LogicalTask parent = state.rootTask();
    for (int i = 0; i < LogicalTask.MAX_CHILDREN; i++) {
      LogicalTask child = LogicalTask.pendingChild(parent, i);
      child.resolve("child");
      assertFalse(child.isInline(), "child " + i + " is under the cap");
    }
    LogicalTask overCap = LogicalTask.pendingChild(parent, 0);
    LogicalTask another = LogicalTask.pendingChild(parent, 0);

    overCap.resolve("child");
    another.resolve("child");

    assertFalse(overCap.isInline());
    int summaryId = LogicalTask.MAX_CHILDREN + 2;
    assertEquals(summaryId, overCap.id(), "after the root and the recorded children");
    assertEquals(summaryId, another.id());
    assertEquals(LogicalTask.MAX_CHILDREN + 1, sink.edges.size(), "one FORK for the summary");
    assertArrayEquals(
        new long[] {LRS, parent.id(), summaryId, LogicalTaskSink.FORK},
        sink.edges.get(LogicalTask.MAX_CHILDREN));
  }

  @Test
  void segmentCarriesTheTaskFields() {
    LogicalTraceState state = trace(2000);
    LogicalTask child = LogicalTask.pendingChild(state.rootTask(), 11L);
    child.describe(LogicalTasksTest.class);
    child.claimPool("cpu-intensive-");
    child.claimPool("other-");

    child.emitSegment(5L, 20L, 30L);
    state.rootTask().emitSegment(5L, 20L, 30L);

    assertEquals(2, sink.tasks.size());
    assertArrayEquals(
        new Object[] {
          LRS,
          5L,
          2,
          LogicalTasksTest.class.getName(),
          "cpu-intensive-",
          11L,
          20L,
          30L,
          LogicalTaskSink.READY_KNOWN
        },
        sink.tasks.get(0));
    assertArrayEquals(
        new Object[] {LRS, 5L, 1, "", "", 10L, 20L, 30L, LogicalTaskSink.READY_KNOWN},
        sink.tasks.get(1),
        "a root segment is ready at root start and is not the anchor");
  }

  @Test
  void forkReturnsNullOnceTheTraceIsExhausted() {
    LogicalTasks engine = engine(1.0, 2000);
    LogicalTraceState state = trace(1);

    assertNull(engine.fork(Context.root(), state));
  }

  @Test
  void forkParentIsTheContextTaskOfTheSameTrace() {
    LogicalTasks engine = engine(1.0, 2000);
    LogicalTraceState state = trace(2000);
    LogicalTraceState otherTrace = trace(2000);
    LogicalTask parent = LogicalTask.pendingChild(state.rootTask(), 11L);
    parent.resolve("parent");
    Context context = spanContext(state).with(LogicalTask.CONTEXT_KEY, parent);
    Context foreign = spanContext(state).with(LogicalTask.CONTEXT_KEY, otherTrace.rootTask());

    LogicalTask child = engine.fork(context, state);
    LogicalTask rootChild = engine.fork(foreign, state);

    assertSame(parent, child.parent);
    assertSame(state.rootTask(), rootChild.parent, "a task of another trace is not a parent");
    assertSame(parent, LogicalTasks.taskOf(context));
    assertSame(state.rootTask(), LogicalTasks.taskOf(spanContext(state)));
    assertNull(LogicalTasks.taskOf(Context.root()));
    assertNull(LogicalTasks.taskOf(spanContext(null)));
  }

  @Test
  void integrationHooksActOnTheCurrentSampledTrace() {
    LogicalTasks engine = engine(1.0, 2000);
    LogicalTraceState state = trace(2000);
    LogicalTask current = LogicalTask.pendingChild(state.rootTask(), 11L);
    current.resolve("current");
    try (ContextScope ignored =
        spanContext(state).with(LogicalTask.CONTEXT_KEY, current).attach()) {
      assertEquals(2, engine.currentTaskId());
      int forked = engine.onTaskFork((Runnable) () -> {});
      engine.onTaskComplete(forked, 9);
      engine.onTaskComplete(forked, 0);
      engine.onJoinCreate(new int[] {2, 0}, 9, true);
      engine.onJoinCreate(new int[] {2}, 10, false);
    }

    assertArrayEquals(new long[] {LRS, 1, 2, LogicalTaskSink.FORK}, sink.edges.get(0));
    assertArrayEquals(new long[] {LRS, 2, 3, LogicalTaskSink.FORK}, sink.edges.get(1));
    assertArrayEquals(new long[] {LRS, 3, 9, LogicalTaskSink.COMPLETE}, sink.edges.get(2));
    assertArrayEquals(new long[] {LRS, 2, 9, LogicalTaskSink.JOIN_AND}, sink.edges.get(3));
    assertArrayEquals(new long[] {LRS, 0, 9, LogicalTaskSink.JOIN_AND}, sink.edges.get(4));
    assertArrayEquals(new long[] {LRS, 2, 10, LogicalTaskSink.JOIN_OR}, sink.edges.get(5));
    assertEquals(6, sink.edges.size(), "a COMPLETE edge to task 0 is dropped");
  }

  @Test
  void expiredTraceHasNoTaskForTheHooks() {
    LogicalTraceState expired = new LogicalTraceState(sink, LRS, System.nanoTime() - 1, 2000, 10L);
    LogicalTask child = LogicalTask.pendingChild(expired.rootTask(), 11L);
    Context context = spanContext(expired).with(LogicalTask.CONTEXT_KEY, child);

    assertSame(expired, LogicalTasks.traceOf(context));
    assertNull(LogicalTasks.taskOf(context), "late work of an expired trace runs as unsampled");
    try (ContextScope ignored = context.attach()) {
      assertNull(LogicalTasks.currentTask());
      assertEquals(0, engine(1.0, 2000).currentTaskId());
    }
  }

  @Test
  void integrationHooksIgnoreUnsampledContexts() {
    LogicalTasks engine = engine(1.0, 2000);
    try (ContextScope ignored = spanContext(null).attach()) {
      assertEquals(0, engine.currentTaskId());
      assertEquals(0, engine.onTaskFork((Runnable) () -> {}));
      engine.onTaskComplete(2, 3);
      engine.onJoinCreate(new int[] {2}, 3, true);
    }
    assertTrue(sink.edges.isEmpty());
  }

  @Test
  void rootFinishEmitsTheAnchorWithTheOperationName() {
    LogicalTasks engine = engine(1.0, 2000);
    LogicalTraceState state = trace(2000);

    engine.onRootFinished(state, 7L, "servlet.request");

    assertEquals(1, sink.tasks.size());
    assertEquals("servlet.request", sink.tasks.get(0)[3]);
    assertEquals(LogicalTraceState.ROOT_TASK_ID, sink.tasks.get(0)[2]);
    assertEquals((Object) ANCHOR_FLAGS, sink.tasks.get(0)[8]);
  }

  @Test
  void rootFinishLinksTheCompletingTaskIntoTheRootBeforeTheAnchor() {
    LogicalTasks engine = engine(1.0, 2000);
    LogicalTraceState state = trace(2000);
    LogicalTask stage = LogicalTask.pendingChild(state.rootTask(), 11L);
    stage.resolve("stage");
    engine.bindThreadHooks(new FixedCompleter(stage));

    engine.onRootFinished(state, 7L, "servlet.request");

    assertEquals(2, sink.edges.size(), "the FORK of the stage, then the sink edge");
    assertArrayEquals(
        new long[] {LRS, 2, LogicalTraceState.ROOT_TASK_ID, LogicalTaskSink.COMPLETE},
        sink.edges.get(1));
    assertEquals(1, sink.tasks.size());
    assertEquals((Object) ANCHOR_FLAGS, sink.tasks.get(0)[8]);
  }

  @Test
  void rootFinishedByTheRootOrOffTaskHasNoSinkEdge() {
    LogicalTasks engine = engine(1.0, 2000);
    LogicalTraceState byRoot = trace(2000);
    LogicalTraceState offTask = trace(2000);

    engine.bindThreadHooks(new FixedCompleter(byRoot.rootTask()));
    engine.onRootFinished(byRoot, 7L, "op");
    engine.bindThreadHooks(new FixedCompleter(null));
    engine.onRootFinished(offTask, 8L, "op");

    assertTrue(sink.edges.isEmpty());
    assertEquals(2, sink.tasks.size(), "both anchors");
  }

  @Test
  void sinkEdgeBypassesTheBudgetLikeTheAnchorButNotTheDeadline() {
    LogicalTraceState spent = trace(1);
    LogicalTraceState expired = new LogicalTraceState(sink, LRS, System.nanoTime() - 1, 2000, 10L);
    assertFalse(spent.tryEmit(), "the regular budget is spent");

    assertTrue(spent.emitRoot(7L, "root.op", 5, 50L));
    assertFalse(expired.emitRoot(7L, "root.op", 5, 50L));

    assertEquals(1, sink.edges.size(), "the sink edge of the spent trace only");
    assertArrayEquals(
        new long[] {LRS, 5, LogicalTraceState.ROOT_TASK_ID, LogicalTaskSink.COMPLETE},
        sink.edges.get(0));
    assertEquals(1, sink.tasks.size());
  }

  @Test
  void lambdaTypesLoseTheirAddressSuffix() {
    Supplier<String> lambda = () -> "x";
    String type = LogicalTasks.taskType(lambda.getClass());

    assertEquals(LogicalTasksTest.class.getName() + "$$Lambda", type);
    assertEquals("a.Foo$$Lambda", LogicalTasks.normalizeTypeName("a.Foo$$Lambda/0x0000000801234"));
    assertEquals("a.Foo$$Lambda", LogicalTasks.normalizeTypeName("a.Foo$$Lambda$14/1234567"));
    assertEquals("a.Hidden", LogicalTasks.normalizeTypeName("a.Hidden/0x0000000801234"));
    assertEquals("a.Foo$Inner", LogicalTasks.normalizeTypeName("a.Foo$Inner"));
  }

  @Test
  void poolIdDropsTheThreadIndex() {
    assertEquals("cpu-intensive-", LogicalTasks.poolIdOf(new Thread("cpu-intensive-31")));
    assertEquals(
        "ForkJoinPool-1-worker-", LogicalTasks.poolIdOf(new Thread("ForkJoinPool-1-worker-3")));
    assertEquals("main", LogicalTasks.poolIdOf(new Thread("main")));
    assertEquals("", LogicalTasks.poolIdOf(new Thread("")));
  }

  @Test
  void staticHooksAreInertWhenCpaIsNotConfigured() {
    assertFalse(LogicalTasks.CONFIGURED, "the test JVM does not set dd.profiling.cpa.enabled");
    LogicalTasks installed = engine(1.0, 2000);
    LogicalTasks.install(installed);
    try {
      assertNull(LogicalTasks.active());
      assertSame(LogicalTaskApi.NOOP, LogicalTasks.api());
      LogicalTasks.onMount();
      LogicalTasks.onUnmount();
      assertNull(LogicalTasks.beginWait());
      assertSame(Context.root(), LogicalTasks.taskContext(null, new Object(), Context.root()));
    } finally {
      LogicalTasks.uninstall(installed);
    }
    assertTrue(sink.taskIds.isEmpty());
  }

  private static Context spanContext(LogicalTraceState state) {
    AgentTraceCollector collector = mock(AgentTraceCollector.class);
    when(collector.getLogicalTraceState()).thenReturn(state);
    AgentSpanContext spanContext = mock(AgentSpanContext.class);
    when(spanContext.getTraceCollector()).thenReturn(collector);
    AgentSpan span = mock(AgentSpan.class);
    when(span.spanContext()).thenReturn(spanContext);
    return Context.root().with(SPAN_KEY, span);
  }

  /** Thread hooks whose calling thread always finishes in {@code completer}. */
  private static final class FixedCompleter implements LogicalTasks.ThreadHooks {
    private final LogicalTask completer;

    FixedCompleter(LogicalTask completer) {
      this.completer = completer;
    }

    @Override
    public void onMount() {}

    @Override
    public void onUnmount() {}

    @Override
    public LogicalTask completingTask(LogicalTraceState trace) {
      return completer;
    }

    @Override
    public LogicalTask beginWait() {
      return null;
    }

    @Override
    public void endWait(LogicalTask waiting) {}
  }

  private static final class TestForkJoinTask extends ForkJoinTask<Void> {
    @Override
    public Void getRawResult() {
      return null;
    }

    @Override
    protected void setRawResult(Void value) {}

    @Override
    protected boolean exec() {
      return true;
    }
  }
}
