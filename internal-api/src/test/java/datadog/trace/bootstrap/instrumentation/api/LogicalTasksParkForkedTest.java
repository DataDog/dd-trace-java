package datadog.trace.bootstrap.instrumentation.api;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_PARK_EDGES;
import static datadog.trace.bootstrap.instrumentation.api.InternalContextKeys.SPAN_KEY;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Park and unpark edges: a task that unparks a waiting thread completes the task that waited.
 * Forked: {@link LogicalTasks#CONFIGURED} and {@link LogicalTasks#PARK_EDGES} are read once per
 * JVM.
 */
@ExtendWith(WithConfigExtension.class)
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_PARK_EDGES, value = "true")
class LogicalTasksParkForkedTest {
  private static final long TTL = SECONDS.toNanos(60);
  private static final long LRS = 42L;
  // longer than the shortest park that is split
  private static final long LONG_PARK_MILLIS = 20;

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();
  private final LogicalTasks engine = new LogicalTasks(sink, 1.0, 2000, TTL);
  private final RecordingThreadHooks hooks = new RecordingThreadHooks();
  private final List<LogicalTraceState> states = new ArrayList<>();
  private final LogicalTraceState trace = newTrace(LRS);
  private final LogicalTask waiting = trace.rootTask();
  private final LogicalTask unparker = recordedChild(waiting);

  private LogicalTraceState newTrace(long localRootSpanId) {
    LogicalTraceState state =
        new LogicalTraceState(sink, localRootSpanId, System.nanoTime() + TTL, 2000, 10L);
    states.add(state);
    return state;
  }

  @BeforeEach
  void install() {
    engine.bindThreadHooks(hooks);
    LogicalTasks.install(engine);
  }

  @AfterEach
  void uninstall() {
    LogicalTasks.uninstall(engine);
    for (LogicalTraceState state : states) {
      state.emitRoot(7L, "op", 0, 50L); // no sampled trace stays live
    }
  }

  @Test
  void parkWokenByATaskOfTheTraceIsSplitAndTheWaiterIsCompletedByIt() throws Exception {
    long before = sink.ticks.get();

    parkedThread(waiting, LONG_PARK_MILLIS, thread -> unparkAs(unparker, thread, false));

    assertEquals(1, hooks.splits.size());
    Object[] split = hooks.splits.get(0);
    assertSame(waiting, split[0]);
    assertTrue((long) split[1] > before, "the park started at a tick of its own");
    assertSame(unparker, split[2], "the split carries the COMPLETE edge from the unparker");
  }

  @Test
  void parkWokenWhileDispatchingALinkedResumeIsSplitWithoutAnEdge() throws Exception {
    parkedThread(waiting, LONG_PARK_MILLIS, thread -> unparkAs(unparker, thread, true));

    assertEquals(1, hooks.splits.size());
    assertSame(waiting, hooks.splits.get(0)[0]);
    assertNull(hooks.splits.get(0)[2], "the resumed coroutine has the edge already");
  }

  @Test
  void parkWokenByAnotherTraceOrByItsOwnTaskIsLeftAlone() throws Exception {
    LogicalTraceState other = newTrace(43L);
    LogicalTask foreign = recordedChild(other.rootTask());

    parkedThread(waiting, LONG_PARK_MILLIS, thread -> unparkAs(foreign, thread, false));
    parkedThread(waiting, LONG_PARK_MILLIS, thread -> unparkAs(waiting, thread, false));

    assertTrue(hooks.splits.isEmpty(), "no edge links tasks of two traces, or a task to itself");
  }

  @Test
  void parkNobodyEndedChangesNothing() throws Exception {
    parkedThread(waiting, 0, thread -> {});

    assertTrue(hooks.splits.isEmpty());
  }

  @Test
  void unparkOfARunningThreadOrOfNoThreadIsNotRecorded() throws Exception {
    hooks.openSegment = waiting;
    Object token = LogicalTasks.enterPark();

    unparkAs(unparker, Thread.currentThread(), false); // the calling thread is running
    LogicalTasks.onUnpark(null);
    Thread.sleep(LONG_PARK_MILLIS);
    LogicalTasks.exitPark(token);

    assertTrue(hooks.splits.isEmpty());
  }

  @Test
  void unparkOfAThreadThatNoTaskOfATraceRunsOnIsNotRecorded() throws Exception {
    hooks.openSegment = waiting;

    onWaitingThread(
        thread -> LogicalTasks.onUnpark(thread), // no context, so no task
        () -> {
          Object token = LogicalTasks.enterPark();
          sleep(LONG_PARK_MILLIS);
          LogicalTasks.exitPark(token);
        });

    assertTrue(hooks.splits.isEmpty());
  }

  @Test
  void unparkBeforeThePermitIsWaitedForIsForgottenWhenTheParkBegins() throws Exception {
    hooks.openSegment = waiting;

    onWaitingThread(
        thread -> unparkAs(unparker, thread, false),
        () -> {
          Object token = LogicalTasks.enterPark();
          sleep(LONG_PARK_MILLIS);
          LogicalTasks.exitPark(token);
        });

    assertTrue(hooks.splits.isEmpty(), "that unpark woke nothing of this park");
  }

  @Test
  void exitOfNoParkChangesNothing() {
    LogicalTasks.exitPark(null);
    LogicalTasks.exitPark(new Object());

    assertTrue(hooks.splits.isEmpty());
  }

  @Test
  void parkOfAThreadWithoutAnOpenSegmentOrHooksIsNotTracked() {
    assertNull(LogicalTasks.enterPark(), "no open segment");

    LogicalTasks.uninstall(engine);

    assertNull(LogicalTasks.enterPark(), "no engine");
  }

  @Test
  void mountedThreadGetsAnEdgeFromTheTaskThatUnparkedItWhileUnmounted() throws Exception {
    int edges = sink.edges.size();

    onWaitingThread(
        thread -> unparkAs(unparker, thread, false), () -> LogicalTasks.onWake(waiting));

    assertEquals(edges + 1, sink.edges.size());
    assertArrayEquals(
        new long[] {LRS, unparker.id(), waiting.id(), LogicalTaskSink.COMPLETE},
        sink.edges.get(edges));
  }

  @Test
  void mountedThreadWokenByAResumeDispatchGetsNoEdgeOfItsOwn() throws Exception {
    int edges = sink.edges.size();

    onWaitingThread(thread -> unparkAs(unparker, thread, true), () -> LogicalTasks.onWake(waiting));
    onWaitingThread(thread -> {}, () -> LogicalTasks.onWake(waiting));

    assertEquals(edges, sink.edges.size());
  }

  @Test
  void forgottenUnparkerGivesNoEdgeAtTheMount() throws Exception {
    int edges = sink.edges.size();

    onWaitingThread(
        thread -> unparkAs(unparker, thread, false),
        () -> {
          LogicalTasks.dropUnparker();
          LogicalTasks.onWake(waiting);
        });

    assertEquals(edges, sink.edges.size());
  }

  @Test
  void wakeEdgeLinksTwoDifferentRecordedTasksOfOneTrace() {
    LogicalTraceState other = newTrace(43L);
    LogicalTask foreign = recordedChild(other.rootTask());
    LogicalTask pending = LogicalTask.pendingChild(waiting, 20L);
    int edges = sink.edges.size();

    LogicalTasks.emitWakeEdge(waiting, waiting);
    LogicalTasks.emitWakeEdge(foreign, waiting);
    LogicalTasks.emitWakeEdge(pending, waiting);
    assertEquals(edges, sink.edges.size(), "itself, another trace, a task with no id");
    LogicalTasks.emitWakeEdge(unparker, waiting);

    assertEquals(edges + 1, sink.edges.size());
    assertArrayEquals(
        new long[] {LRS, unparker.id(), waiting.id(), LogicalTaskSink.COMPLETE},
        sink.edges.get(edges));
  }

  @Test
  void resumeDispatchNestsAndRestoresTheOuterOne() throws Exception {
    assertNull(LogicalTasks.beginResumeDispatch(), "no task runs on this thread");
    LogicalTasks.endResumeDispatch(new Object()); // a thread that never began one

    try (ContextScope ignoredOuter = contextOf(waiting).attach()) {
      Object first = LogicalTasks.beginResumeDispatch();
      assertNotNull(first);
      assertFalse(first instanceof LogicalTask, "no dispatch was in progress");
      try (ContextScope ignoredInner = contextOf(unparker).attach()) {
        Object second = LogicalTasks.beginResumeDispatch();
        assertSame(waiting, second, "the outer dispatch");
        LogicalTasks.endResumeDispatch(second);
        Object again = LogicalTasks.beginResumeDispatch();
        assertSame(waiting, again, "ended back to the outer one's task");
        LogicalTasks.endResumeDispatch(again);
      }
      LogicalTasks.endResumeDispatch(first);
      Object afterwards = LogicalTasks.beginResumeDispatch();
      assertFalse(afterwards instanceof LogicalTask, "all dispatches ended");
      LogicalTasks.endResumeDispatch(afterwards);
    }
  }

  /**
   * Unparks {@code thread} as {@code task}, in a resume dispatch of it when {@code dispatching}.
   */
  private void unparkAs(LogicalTask task, Thread thread, boolean dispatching) {
    try (ContextScope ignored = contextOf(task).attach()) {
      Object token = dispatching ? LogicalTasks.beginResumeDispatch() : null;
      LogicalTasks.onUnpark(thread);
      if (dispatching) {
        LogicalTasks.endResumeDispatch(token);
      }
    }
  }

  private static Context contextOf(LogicalTask task) {
    return Context.root()
        .with(SPAN_KEY, TestSpans.span(1L, task.trace()))
        .with(LogicalTask.CONTEXT_KEY, task);
  }

  private static LogicalTask recordedChild(LogicalTask parent) {
    LogicalTask child = LogicalTask.pendingChild(parent, 20L);
    child.describeAs("child");
    return child;
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * A thread parks in the open segment of {@code segmentTask}: {@code unparkSide} acts on it once
   * it waits, after {@code parkMillis} of park, then it wakes and ends its park.
   */
  private void parkedThread(LogicalTask segmentTask, long parkMillis, Consumer<Thread> unparkSide)
      throws Exception {
    hooks.openSegment = segmentTask;
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch woken = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread thread =
        new Thread(
            () -> {
              try {
                Object token = LogicalTasks.enterPark();
                assertNotNull(token);
                entered.countDown();
                woken.await();
                LogicalTasks.exitPark(token);
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            "parker");
    thread.start();
    try {
      assertTrue(entered.await(10, SECONDS));
      awaitWaiting(thread);
      sleep(parkMillis);
      unparkSide.accept(thread);
    } finally {
      woken.countDown();
    }
    finish(thread, failure);
  }

  /**
   * A thread waits until {@code mainSide} acted on it, then runs {@code threadSide}: the unparker
   * sees a waiting thread whose wake the thread side then handles.
   */
  private void onWaitingThread(Consumer<Thread> mainSide, Runnable threadSide) throws Exception {
    CountDownLatch go = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread thread =
        new Thread(
            () -> {
              try {
                go.await();
                threadSide.run();
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            "waiter");
    thread.start();
    try {
      awaitWaiting(thread);
      mainSide.accept(thread);
    } finally {
      go.countDown();
    }
    finish(thread, failure);
  }

  private static void awaitWaiting(Thread thread) {
    long deadline = System.nanoTime() + SECONDS.toNanos(10);
    while (thread.getState() != Thread.State.WAITING
        && thread.getState() != Thread.State.TIMED_WAITING) {
      assertTrue(System.nanoTime() < deadline, "the thread never waited: " + thread.getState());
      sleep(1);
    }
  }

  private static void finish(Thread thread, AtomicReference<Throwable> failure) throws Exception {
    thread.join(10_000);
    assertFalse(thread.isAlive());
    Throwable thrown = failure.get();
    if (thrown != null) {
      throw new AssertionError(thrown);
    }
  }
}
