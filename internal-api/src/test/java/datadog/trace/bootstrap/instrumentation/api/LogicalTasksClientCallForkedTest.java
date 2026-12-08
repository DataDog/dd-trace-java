package datadog.trace.bootstrap.instrumentation.api;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.InternalContextKeys.SPAN_KEY;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.environment.ThreadSupport;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import io.grpc.internal.SerializingExecutor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The hooks that tasks, calls and waits of a sampled trace go through. Forked: {@link
 * LogicalTasks#CONFIGURED} is read once per JVM.
 */
@ExtendWith(WithConfigExtension.class)
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class LogicalTasksClientCallForkedTest {
  private static final long TTL = SECONDS.toNanos(60);
  private static final long LRS = 42L;
  private static final long ROOT_SPAN = 1L;
  private static final long CALL_SPAN = 7L;
  private static final String BOUNDED = "remote:http:bounded:svc";
  private static final String REMOTE = "remote:grpc:UNARY:pkg.Service/Method";

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();
  private final LogicalTasks engine = new LogicalTasks(sink, 1.0, 2000, TTL);
  private final RecordingThreadHooks hooks = new RecordingThreadHooks();
  private final List<LogicalTraceState> states = new ArrayList<>();
  private final LogicalTraceState trace = newTrace(LRS, System.nanoTime() + TTL, 2000);
  private final AgentSpan rootSpan = span(ROOT_SPAN, trace);

  private LogicalTraceState newTrace(long localRootSpanId, long deadlineNanos, int budget) {
    LogicalTraceState state =
        new LogicalTraceState(sink, localRootSpanId, deadlineNanos, budget, 10L);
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
  void clientCallIsForkedFromTheCurrentTaskAndClosedAtTheFinish() {
    sink.keepsEdgeTicks = true;
    hooks.endsCallerWait = true;
    AgentSpan callSpan = span(CALL_SPAN, trace);

    LogicalTasks.forkClientCall(callSpan, BOUNDED);

    LogicalTask call = LogicalTasks.openClientCall(callSpan);
    assertNotNull(call);
    assertTrue(call.isRemoteCall());
    assertSame(trace.rootTask(), call.issuer());
    assertSame(Thread.currentThread(), call.issuerThread());
    assertTrue(sink.edges.isEmpty(), "the FORK edge waits until the call is used");

    LogicalTasks.closeClientCall(trace, CALL_SPAN);

    assertNull(LogicalTasks.openClientCall(callSpan));
    assertTrue(call.isRemoteClosed());
    assertNull(call.issuerThread());
    assertEquals(1, sink.edges.size());
    assertArrayEquals(
        new long[] {LRS, LogicalTraceState.ROOT_TASK_ID, call.id(), LogicalTaskSink.FORK},
        sink.edges.get(0));
    assertEquals(call.forkTicks(), (long) sink.edgeTicks.get(0), "stamped at the fork");
    assertEquals(1, sink.tasks.size(), "the marker that carries the type of the call");
    assertEquals(BOUNDED, sink.tasks.get(0)[3]);
    assertEquals(CALL_SPAN, sink.tasks.get(0)[1]);
    assertEquals(Collections.singletonList("endCallerWait"), hooks.calls);
  }

  @Test
  void closingASpanWithoutACallDoesNothing() {
    LogicalTasks.closeClientCall(trace, CALL_SPAN);

    assertTrue(sink.edges.isEmpty());
    assertTrue(sink.tasks.isEmpty());
    assertTrue(hooks.calls.isEmpty());
  }

  @Test
  void closingACallWithoutThreadHooksStillRecordsIt() {
    LogicalTasks.install(new LogicalTasks(sink, 1.0, 2000, TTL)); // no thread hooks bound
    AgentSpan callSpan = span(CALL_SPAN, trace);
    LogicalTasks.forkClientCall(callSpan, BOUNDED);

    LogicalTasks.closeClientCall(trace, CALL_SPAN);

    assertEquals(1, sink.tasks.size());
    assertTrue(hooks.calls.isEmpty());
  }

  @Test
  void aSpanHasOneClientCall() {
    AgentSpan callSpan = span(CALL_SPAN, trace);
    LogicalTasks.forkClientCall(callSpan, BOUNDED);
    LogicalTask first = LogicalTasks.openClientCall(callSpan);

    LogicalTasks.forkClientCall(callSpan, BOUNDED);

    assertSame(first, LogicalTasks.openClientCall(callSpan));
    assertEquals(1, sink.edges.size(), "one FORK for the one call");
  }

  @Test
  void callIssuedFromInsideARemoteCallsCallbackIsNotForked() {
    LogicalTask outer =
        LogicalTasks.forkRemoteCall(Context.root().with(SPAN_KEY, rootSpan), REMOTE);
    assertNotNull(outer);
    AgentSpan callSpan = span(CALL_SPAN, trace);

    try (ContextScope ignored = LogicalTasks.attachRemoteCall(rootSpan, outer)) {
      LogicalTasks.forkClientCall(callSpan, BOUNDED);
    }

    assertNull(LogicalTasks.openClientCall(callSpan));
  }

  @Test
  void clientCallOfAnUnsampledExpiredOrUnknownTraceIsNotForked() {
    LogicalTraceState expired = newTrace(43L, System.nanoTime() - 1, 2000);
    AgentSpan expiredSpan = span(8L, expired);
    AgentSpan unsampled = span(9L, null);

    LogicalTasks.forkClientCall(expiredSpan, BOUNDED);
    LogicalTasks.forkClientCall(unsampled, BOUNDED);

    assertNull(LogicalTasks.openClientCall(expiredSpan));
    assertNull(LogicalTasks.openClientCall(unsampled));
    assertTrue(sink.edges.isEmpty());
  }

  @Test
  void clientCallNeedsAnInstalledEngineAndALiveTrace() {
    AgentSpan callSpan = span(CALL_SPAN, trace);
    LogicalTasks.uninstall(engine);
    LogicalTasks.forkClientCall(callSpan, BOUNDED);
    LogicalTasks.install(engine);
    assertNull(LogicalTasks.openClientCall(callSpan));

    trace.emitRoot(7L, "op", 0, 50L);
    LogicalTasks.forkClientCall(callSpan, BOUNDED);

    assertNull(LogicalTasks.openClientCall(callSpan), "no live trace: the hook does nothing");
  }

  @Test
  void clientCallOfATraceThatRecordsNoMoreTasksIsNotForked() {
    LogicalTraceState full = newTrace(43L, System.nanoTime() + TTL, 1);
    AgentSpan callSpan = span(CALL_SPAN, full);

    LogicalTasks.forkClientCall(callSpan, BOUNDED);

    assertNull(LogicalTasks.openClientCall(callSpan));
    assertTrue(full.budgetExhausted());
  }

  @Test
  void exactCallReplacesTheBoundedCallOfItsParentSpan() {
    sink.keepsEdgeTicks = true;
    AgentSpan callSpan = span(CALL_SPAN, trace);
    LogicalTasks.forkClientCall(callSpan, BOUNDED);
    LogicalTask bounded = LogicalTasks.openClientCall(callSpan);

    LogicalTasks.supersedeBoundedCall(null);
    LogicalTasks.supersedeBoundedCall(span(99L, trace));
    assertSame(bounded, LogicalTasks.openClientCall(callSpan), "another span's call is kept");
    LogicalTasks.supersedeBoundedCall(callSpan);
    LogicalTasks.closeClientCall(trace, CALL_SPAN);

    assertNull(LogicalTasks.openClientCall(callSpan));
    assertTrue(bounded.isRemoteClosed());
    assertTrue(sink.edges.isEmpty(), "the replaced call leaves nothing in the events");
    assertTrue(sink.tasks.isEmpty());
  }

  @Test
  void supersedingNeedsALiveTrace() {
    AgentSpan callSpan = span(CALL_SPAN, trace);
    LogicalTasks.forkClientCall(callSpan, BOUNDED);
    LogicalTask bounded = LogicalTasks.openClientCall(callSpan);
    trace.emitRoot(7L, "op", 0, 50L);

    LogicalTasks.supersedeBoundedCall(callSpan);

    assertFalse(bounded.isRemoteClosed());
  }

  @Test
  void virtualThreadBlockedInItsCallIsWokenByTheCallOnce() {
    sink.keepsEdgeTicks = true;
    AgentSpan callSpan = span(CALL_SPAN, trace);
    LogicalTasks.forkClientCall(callSpan, BOUNDED);
    LogicalTask call = LogicalTasks.openClientCall(callSpan);
    Context active = Context.root().with(SPAN_KEY, callSpan);

    LogicalTasks.wakeClientCall(active);
    assertTrue(sink.edges.isEmpty(), "a remount of a thread that did not block adds nothing");

    LogicalTasks.blockInClientCall(active);
    LogicalTasks.wakeClientCall(active);
    LogicalTasks.wakeClientCall(active);

    assertEquals(2, sink.edges.size(), "the FORK edge, then one COMPLETE");
    assertArrayEquals(
        new long[] {LRS, LogicalTraceState.ROOT_TASK_ID, call.id(), LogicalTaskSink.FORK},
        sink.edges.get(0));
    assertArrayEquals(
        new long[] {LRS, call.id(), LogicalTraceState.ROOT_TASK_ID, LogicalTaskSink.COMPLETE},
        sink.edges.get(1));
  }

  @Test
  void blockAndWakeOfSpansWithoutACallDoNothing() {
    Context noCall = Context.root().with(SPAN_KEY, span(CALL_SPAN, trace));

    LogicalTasks.blockInClientCall(noCall);
    LogicalTasks.wakeClientCall(noCall);
    LogicalTasks.blockInClientCall(Context.root());
    LogicalTasks.wakeClientCall(Context.root());

    assertTrue(sink.edges.isEmpty());
  }

  @Test
  void threadThatDidNotIssueTheCallNeitherBlocksNorWakesIt() throws Exception {
    AgentSpan callSpan = span(CALL_SPAN, trace);
    LogicalTasks.forkClientCall(callSpan, BOUNDED);
    LogicalTask call = LogicalTasks.openClientCall(callSpan);
    Context active = Context.root().with(SPAN_KEY, callSpan);

    onOtherThread(() -> {
      LogicalTasks.blockInClientCall(active);
      return null;
    });
    assertFalse(call.takeBlocked(), "the other thread is not blocked in the call");

    LogicalTasks.blockInClientCall(active);
    onOtherThread(() -> {
      LogicalTasks.wakeClientCall(active);
      return null;
    });

    assertTrue(sink.edges.stream().noneMatch(e -> e[3] == LogicalTaskSink.COMPLETE));
    assertTrue(call.takeBlocked(), "the issuer is still blocked");
  }

  @Test
  void blockingWaitInTheCallIsCompletedByItOnce() throws Exception {
    sink.keepsEdgeTicks = true;
    AgentSpan callSpan = span(CALL_SPAN, trace);
    LogicalTasks.forkClientCall(callSpan, BOUNDED);
    LogicalTask call = LogicalTasks.openClientCall(callSpan);
    LogicalTask other = recordedChild(trace.rootTask());
    LogicalTask waiting = trace.rootTask();

    assertFalse(LogicalTasks.inActiveClientCall(), "no span is active");
    assertFalse(LogicalTasks.completeWaitFromActiveCall(waiting));
    try (ContextScope ignored = Context.root().with(SPAN_KEY, callSpan).attach()) {
      assertTrue(LogicalTasks.inActiveClientCall());
      assertFalse(LogicalTasks.completeWaitFromActiveCall(other), "another task's wait");
      assertTrue(LogicalTasks.completeWaitFromActiveCall(waiting));
      assertFalse(LogicalTasks.completeWaitFromActiveCall(waiting), "one completion per call");
      assertFalse(
          attachedOnOtherThread(callSpan, LogicalTasks::inActiveClientCall),
          "it did not issue the call");
      assertFalse(
          attachedOnOtherThread(callSpan, () -> LogicalTasks.completeWaitFromActiveCall(waiting)),
          "nor can it complete a wait of the call");
    }

    int last = sink.edges.size() - 1;
    assertArrayEquals(
        new long[] {LRS, call.id(), waiting.id(), LogicalTaskSink.COMPLETE}, sink.edges.get(last));
  }

  @Test
  void waitInTheCallNeedsALiveTrace() {
    AgentSpan callSpan = span(CALL_SPAN, trace);
    LogicalTasks.forkClientCall(callSpan, BOUNDED);
    trace.emitRoot(7L, "op", 0, 50L);

    try (ContextScope ignored = Context.root().with(SPAN_KEY, callSpan).attach()) {
      assertFalse(LogicalTasks.inActiveClientCall());
      assertFalse(LogicalTasks.completeWaitFromActiveCall(trace.rootTask()));
    }
  }

  @Test
  void closedCallStillCompletesTheWaitOfItsIssuer() {
    AgentSpan callSpan = span(CALL_SPAN, trace);
    LogicalTasks.forkClientCall(callSpan, BOUNDED);
    LogicalTask call = LogicalTasks.openClientCall(callSpan);
    LogicalTasks.closeClientCall(trace, CALL_SPAN);
    LogicalTask other = recordedChild(trace.rootTask());

    assertFalse(LogicalTasks.completeWaitOnCall(call, other), "the call was issued by the root");
    assertTrue(LogicalTasks.completeWaitOnCall(call, trace.rootTask()));
    assertFalse(LogicalTasks.completeWaitOnCall(call, trace.rootTask()), "once");
    assertFalse(
        LogicalTasks.completeWaitOnCall(trace.rootTask(), other), "the root was issued by no task");
  }

  @Test
  void deliveryOfARemoteResponseCompletesTheTaskThatForkedTheCallOnce() {
    LogicalTask call = LogicalTasks.forkRemoteCall(Context.root().with(SPAN_KEY, rootSpan), REMOTE);
    call.markRemoteOutput();
    LogicalTask run = LogicalTask.pendingChild(call, 50L);
    run.describe(SerializingExecutor.class);
    assertSame(call, run.remoteCallTask());
    int forks = sink.edges.size();

    LogicalTasks.completeFromDelivery(run, trace.rootTask());
    LogicalTasks.completeFromDelivery(run, trace.rootTask());

    assertEquals(forks + 1, sink.edges.size(), "the call completes its caller once");
    assertArrayEquals(
        new long[] {LRS, call.id(), LogicalTraceState.ROOT_TASK_ID, LogicalTaskSink.COMPLETE},
        sink.edges.get(forks));
  }

  @Test
  void deliveryOnlyCompletesATaskThatLeadsToTheCallOnceItDeliveredSomething() {
    LogicalTask call = LogicalTasks.forkRemoteCall(Context.root().with(SPAN_KEY, rootSpan), REMOTE);
    LogicalTask run = LogicalTask.pendingChild(call, 50L);
    run.describe(SerializingExecutor.class);
    LogicalTask unrelated = recordedChild(trace.rootTask());
    LogicalTask plainRun = recordedChild(trace.rootTask());
    LogicalTraceState other = newTrace(43L, System.nanoTime() + TTL, 2000);
    int edges = sink.edges.size();

    LogicalTasks.completeFromDelivery(run, trace.rootTask());
    assertEquals(edges, sink.edges.size(), "the call delivered nothing yet");
    call.markRemoteOutput();
    LogicalTasks.completeFromDelivery(plainRun, trace.rootTask());
    LogicalTasks.completeFromDelivery(run, unrelated);
    LogicalTasks.completeFromDelivery(run, call);
    LogicalTasks.completeFromDelivery(run, other.rootTask());

    assertEquals(edges, sink.edges.size(), "no delivery here resumes a task that forked the call");
  }

  @Test
  void remoteCallIsForkedFromTheTaskOfItsContext() {
    LogicalTask byContext =
        LogicalTasks.forkRemoteCall(Context.root().with(SPAN_KEY, rootSpan), REMOTE);
    LogicalTask bySpan;
    try (ContextScope ignored = Context.root().attach()) {
      bySpan = LogicalTasks.forkRemoteCall(rootSpan, REMOTE);
    }

    assertNotNull(byContext);
    assertNotNull(bySpan);
    assertTrue(byContext.isRemoteCall());
    assertTrue(bySpan.isRemoteCall());
    assertSame(trace.rootTask(), byContext.issuer());
    assertSame(trace.rootTask(), bySpan.issuer());
    assertEquals(2, sink.edges.size());
    assertArrayEquals(
        new long[] {LRS, LogicalTraceState.ROOT_TASK_ID, byContext.id(), LogicalTaskSink.FORK},
        sink.edges.get(0));
  }

  @Test
  void remoteCallOfNoSampledLiveTraceIsNotForked() {
    LogicalTraceState expired = newTrace(43L, System.nanoTime() - 1, 2000);
    LogicalTraceState full = newTrace(44L, System.nanoTime() + TTL, 1);

    assertNull(LogicalTasks.forkRemoteCall(Context.root(), REMOTE));
    assertNull(LogicalTasks.forkRemoteCall(Context.root().with(SPAN_KEY, span(8L, null)), REMOTE));
    assertNull(
        LogicalTasks.forkRemoteCall(Context.root().with(SPAN_KEY, span(9L, expired)), REMOTE));
    assertNull(LogicalTasks.forkRemoteCall(Context.root().with(SPAN_KEY, span(10L, full)), REMOTE));
    LogicalTasks.uninstall(engine);
    assertNull(LogicalTasks.forkRemoteCall(Context.root().with(SPAN_KEY, rootSpan), REMOTE));
    assertTrue(sink.edges.isEmpty());
  }

  @Test
  void remoteCallTypeNamesTheComponentAndTheService() {
    assertEquals("remote:grpc:bounded:svc", LogicalTasks.boundedCallType("grpc", "svc"));
    assertEquals("remote:http:bounded:", LogicalTasks.boundedCallType("http", null));
  }

  @Test
  void callbackOfARemoteCallRunsInTheCall() {
    LogicalTask call = LogicalTasks.forkRemoteCall(Context.root().with(SPAN_KEY, rootSpan), REMOTE);

    try (ContextScope ignored = LogicalTasks.attachRemoteCall(rootSpan, call)) {
      assertSame(call, LogicalTasks.currentTask());
      assertEquals(call.id(), LogicalTasks.api().currentTaskId());
    }
    assertSame(trace.rootTask(), attachedTask(rootSpan));
  }

  @Test
  void forkedTaskIsNamedAfterItsTypeAndForkedFromTheContextTask() {
    Context context = Context.root().with(SPAN_KEY, rootSpan);

    LogicalTask task = LogicalTasks.forkTask(context, LogicalTasksClientCallForkedTest.class);

    assertNotNull(task);
    assertEquals(LogicalTasks.taskType(LogicalTasksClientCallForkedTest.class), task.taskType());
    assertTrue(task.readyKnown(), "it queues on a dispatcher");
    assertEquals(1, sink.edges.size());
    assertArrayEquals(
        new long[] {LRS, LogicalTraceState.ROOT_TASK_ID, task.id(), LogicalTaskSink.FORK},
        sink.edges.get(0));
  }

  @Test
  void taskOfNoSampledLiveTraceIsNotForked() {
    LogicalTraceState expired = newTrace(43L, System.nanoTime() - 1, 2000);
    LogicalTraceState full = newTrace(44L, System.nanoTime() + TTL, 1);

    assertNull(LogicalTasks.forkTask(Context.root(), getClass()));
    assertNull(LogicalTasks.forkTask(Context.root().with(SPAN_KEY, span(9L, expired)), getClass()));
    assertNull(LogicalTasks.forkTask(Context.root().with(SPAN_KEY, span(10L, full)), getClass()));
    LogicalTasks.uninstall(engine);
    assertNull(LogicalTasks.forkTask(Context.root().with(SPAN_KEY, rootSpan), getClass()));
  }

  @Test
  void tickIsAttachedAsATaskForkedFromItsOwner() {
    Context owner = Context.root().with(SPAN_KEY, rootSpan);
    Runnable tick = () -> {};

    LogicalTask inside;
    try (ContextScope scope = LogicalTasks.forkTick(owner, tick)) {
      assertNotNull(scope);
      inside = Context.current().get(LogicalTask.CONTEXT_KEY);
    }

    assertNotNull(inside);
    assertEquals(LogicalTasks.taskType(tick.getClass()), inside.taskType());
    assertEquals(1, sink.edges.size());
    assertSame(trace.rootTask(), inside.issuer());
  }

  @Test
  void tickOfNoRunningTraceIsNotForked() {
    LogicalTraceState expired = newTrace(43L, System.nanoTime() - 1, 2000);
    LogicalTraceState full = newTrace(44L, System.nanoTime() + TTL, 1);
    LogicalTraceState finished = newTrace(45L, System.nanoTime() + TTL, 2000);
    finished.emitRoot(7L, "op", 0, 50L);
    Runnable tick = () -> {};

    assertNull(LogicalTasks.forkTick(Context.root(), tick));
    assertNull(LogicalTasks.forkTick(Context.root().with(SPAN_KEY, span(9L, expired)), tick));
    assertNull(LogicalTasks.forkTick(Context.root().with(SPAN_KEY, span(10L, full)), tick));
    assertNull(
        LogicalTasks.forkTick(Context.root().with(SPAN_KEY, span(11L, finished)), tick),
        "its root finished");
    LogicalTasks.uninstall(engine);
    assertNull(LogicalTasks.forkTick(Context.root().with(SPAN_KEY, rootSpan), tick));
  }

  @Test
  void resumedAwaiterGetsAnEdgeFromTheTaskThatResumedIt() {
    int slot = LogicalTasks.currentThreadSlot();
    LogicalTask awaiter = recordedChild(trace.rootTask());
    awaiter.deferReady();
    int edges = sink.edges.size();

    LogicalTasks.enterSampledThread(slot);
    try (ContextScope ignored = Context.root().with(SPAN_KEY, rootSpan).attach()) {
      assertTrue(LogicalTasks.resume(awaiter, true));
      assertTrue(awaiter.readyKnown(), "queued: its readiness is stamped now");
    } finally {
      LogicalTasks.exitSampledThread(slot);
    }

    assertEquals(edges + 1, sink.edges.size());
    assertArrayEquals(
        new long[] {LRS, LogicalTraceState.ROOT_TASK_ID, awaiter.id(), LogicalTaskSink.COMPLETE},
        sink.edges.get(edges));
  }

  @Test
  void coroutineResumingItselfIsNeitherLinkedNorQueued() {
    int slot = LogicalTasks.currentThreadSlot();
    LogicalTask awaiter = recordedChild(trace.rootTask());
    awaiter.deferReady();
    int edges = sink.edges.size();

    LogicalTasks.enterSampledThread(slot);
    try (ContextScope ignored =
        Context.root().with(SPAN_KEY, rootSpan).with(LogicalTask.CONTEXT_KEY, awaiter).attach()) {
      assertFalse(LogicalTasks.resume(awaiter, true));
    } finally {
      LogicalTasks.exitSampledThread(slot);
    }

    assertEquals(edges, sink.edges.size());
    assertFalse(awaiter.readyKnown(), "its segment is open: it waits in no queue");
  }

  @Test
  void resumeWithoutACurrentTaskOfTheTraceLinksNothing() {
    int slot = LogicalTasks.currentThreadSlot();
    LogicalTask awaiter = recordedChild(trace.rootTask());
    LogicalTask pending = LogicalTask.pendingChild(trace.rootTask(), 20L);
    LogicalTraceState other = newTrace(43L, System.nanoTime() + TTL, 2000);
    int edges = sink.edges.size();
    awaiter.deferReady();

    assertFalse(LogicalTasks.resume(awaiter, true), "the thread runs no sampled task");
    assertTrue(awaiter.readyKnown(), "but a queued awaiter is still stamped");
    awaiter.deferReady();
    LogicalTasks.enterSampledThread(slot);
    try {
      try (ContextScope ignored = Context.root().with(SPAN_KEY, span(8L, other)).attach()) {
        assertFalse(LogicalTasks.resume(awaiter, false), "a task of another trace");
      }
      try (ContextScope ignored = Context.root().with(SPAN_KEY, rootSpan).attach()) {
        assertFalse(LogicalTasks.resume(pending, false), "an awaiter that was never recorded");
      }
    } finally {
      LogicalTasks.exitSampledThread(slot);
    }

    assertEquals(edges, sink.edges.size());
    assertFalse(awaiter.readyKnown(), "not queued: left unknown");
  }

  @Test
  void completedFutureEdgeComesFromTheCompletingTaskOrFromOutsideTheTrace() {
    int slot = LogicalTasks.currentThreadSlot();
    LogicalTask awaiter = recordedChild(trace.rootTask());
    LogicalTask pending = LogicalTask.pendingChild(trace.rootTask(), 20L);
    LogicalTraceState other = newTrace(43L, System.nanoTime() + TTL, 2000);
    int edges = sink.edges.size();

    LogicalTasks.completeFromCompleter(awaiter);
    LogicalTasks.enterSampledThread(slot);
    try {
      try (ContextScope ignored = Context.root().with(SPAN_KEY, rootSpan).attach()) {
        LogicalTasks.completeFromCompleter(awaiter);
        LogicalTasks.completeFromCompleter(pending);
      }
      try (ContextScope ignored = Context.root().with(SPAN_KEY, span(8L, other)).attach()) {
        LogicalTasks.completeFromCompleter(awaiter);
      }
    } finally {
      LogicalTasks.exitSampledThread(slot);
    }
    LogicalTasks.completeFromOutside(awaiter);
    LogicalTasks.completeFromOutside(pending);

    assertEquals(edges + 4, sink.edges.size(), "a task with no id has no edge");
    int to = awaiter.id();
    assertArrayEquals(new long[] {LRS, 0, to, LogicalTaskSink.COMPLETE}, sink.edges.get(edges));
    assertArrayEquals(
        new long[] {LRS, LogicalTraceState.ROOT_TASK_ID, to, LogicalTaskSink.COMPLETE},
        sink.edges.get(edges + 1));
    assertArrayEquals(new long[] {LRS, 0, to, LogicalTaskSink.COMPLETE}, sink.edges.get(edges + 2));
    assertArrayEquals(new long[] {LRS, 0, to, LogicalTaskSink.COMPLETE}, sink.edges.get(edges + 3));
  }

  @Test
  void streamingRequestGatesTheCallOnlyOnceItDeliveredEverythingAskedFor() {
    LogicalTask call = LogicalTasks.forkRemoteCall(Context.root().with(SPAN_KEY, rootSpan), REMOTE);
    int forks = sink.edges.size();

    try (ContextScope ignored = Context.root().with(SPAN_KEY, rootSpan).attach()) {
      LogicalTasks.onRemoteCallRequest(call, 0);
      LogicalTasks.onRemoteCallRequest(call, 1);
      assertEquals(forks, sink.edges.size(), "the initial request, and nothing to ask for");
      call.markRemoteOutput();
      call.onRemoteMessageDelivered();
      LogicalTasks.onRemoteCallRequest(call, 1);
      assertEquals(forks + 1, sink.edges.size(), "the call waited for this request");
      LogicalTasks.onRemoteCallRequest(call, 1);
      assertEquals(forks + 1, sink.edges.size(), "asked ahead: the call did not wait");
    }

    assertArrayEquals(
        new long[] {LRS, LogicalTraceState.ROOT_TASK_ID, call.id(), LogicalTaskSink.JOIN_AND},
        sink.edges.get(forks));
  }

  @Test
  void sentRequestDataGatesTheCallUntilTheTransportClosedIt() {
    LogicalTask call = LogicalTasks.forkRemoteCall(Context.root().with(SPAN_KEY, rootSpan), REMOTE);
    int forks = sink.edges.size();

    try (ContextScope ignored = Context.root().with(SPAN_KEY, rootSpan).attach()) {
      LogicalTasks.onRemoteCallSend(call);
      assertEquals(forks + 1, sink.edges.size());
      call.markRemoteClosed();
      LogicalTasks.onRemoteCallSend(call);
    }

    assertEquals(forks + 1, sink.edges.size(), "no data is sent to a closed call");
  }

  @Test
  void callIsNotGatedByItsOwnRequestData() {
    LogicalTask call = LogicalTasks.forkRemoteCall(Context.root().with(SPAN_KEY, rootSpan), REMOTE);
    int forks = sink.edges.size();

    try (ContextScope ignored = LogicalTasks.attachRemoteCall(rootSpan, call)) {
      LogicalTasks.onRemoteCallSend(call);
    }

    assertEquals(forks, sink.edges.size());
  }

  @Test
  void apiHooksActOnTheTraceOfTheCurrentContext() {
    Runnable work = () -> {};

    assertEquals(0, engine.currentTaskId());
    assertEquals(0, engine.onTaskFork(work), "no trace");
    engine.onTaskComplete(1, 2);
    engine.onJoinCreate(new int[] {1, 2}, 3, true);
    assertTrue(sink.edges.isEmpty());

    try (ContextScope ignored = Context.root().with(SPAN_KEY, rootSpan).attach()) {
      assertEquals(LogicalTraceState.ROOT_TASK_ID, engine.currentTaskId());
      assertEquals(0, engine.onTaskFork(null), "no task object");
      int child = engine.onTaskFork(work);
      assertEquals(2, child);
      engine.onTaskComplete(child, 0);
      engine.onTaskComplete(child, 5);
      engine.onJoinCreate(new int[] {child, 4}, 0, true);
      engine.onJoinCreate(new int[] {child, 4}, 6, true);
      engine.onJoinCreate(new int[] {child}, 7, false);
    }

    byte[] kinds = new byte[sink.edges.size()];
    for (int i = 0; i < kinds.length; i++) {
      kinds[i] = (byte) sink.edges.get(i)[3];
    }
    assertArrayEquals(
        new byte[] {
          LogicalTaskSink.FORK,
          LogicalTaskSink.COMPLETE,
          LogicalTaskSink.JOIN_AND,
          LogicalTaskSink.JOIN_AND,
          LogicalTaskSink.JOIN_OR
        },
        kinds);
  }

  @Test
  void apiHookOfATraceThatRecordsNoMoreTasksForksNothing() {
    LogicalTraceState full = newTrace(43L, System.nanoTime() + TTL, 1);

    try (ContextScope ignored = Context.root().with(SPAN_KEY, span(8L, full)).attach()) {
      assertEquals(0, engine.onTaskFork((Runnable) () -> {}));
    }
  }

  @Test
  void tasksNamedInsideASchedulerSubmitRunInlineUntilItEnds() {
    CarriedTask named = new CarriedTask(LogicalTask.pendingChild(trace.rootTask(), 20L));
    CarriedTask later = new CarriedTask(LogicalTask.pendingChild(trace.rootTask(), 20L));

    assertTrue(LogicalTasks.enterSchedulerSubmit());
    assertTrue(LogicalTasks.enterSchedulerSubmit());
    LogicalTasks.exitSchedulerSubmit();
    LogicalTasks.describe(named, new Object());
    LogicalTasks.exitSchedulerSubmit();
    LogicalTasks.describe(later, new Object());

    assertTrue(named.task.isInline(), "the nested submit is still in progress");
    assertFalse(later.task.isInline());
    assertTrue(later.task.id() > 0);
  }

  @Test
  void schedulerSubmitIsNotCountedWithoutALiveTrace() {
    trace.emitRoot(7L, "op", 0, 50L);

    assertFalse(LogicalTasks.enterSchedulerSubmit());
  }

  @Test
  void nativeWaitIsAdmittedOnlyForTheSampledTaskThatRunsOnTheThread() {
    int slot = LogicalTasks.currentThreadSlot();
    int budget = trace.budget.get();

    assertFalse(LogicalTasks.admitNativeWait(0));
    assertFalse(LogicalTasks.admitNativeWait(-1));
    assertFalse(LogicalTasks.admitNativeWait(1), "the thread runs no sampled task");
    LogicalTasks.enterSampledThread(slot);
    try {
      assertFalse(LogicalTasks.admitNativeWait(1), "it has no context");
      try (ContextScope ignored = Context.root().with(SPAN_KEY, rootSpan).attach()) {
        assertFalse(LogicalTasks.admitNativeWait(5), "another task id");
        assertEquals(budget, trace.budget.get());
        assertTrue(LogicalTasks.admitNativeWait(LogicalTraceState.ROOT_TASK_ID));
      }
    } finally {
      LogicalTasks.exitSampledThread(slot);
    }

    assertEquals(budget - 1, trace.budget.get(), "the admitted wait took one event slot");
  }

  @Test
  void engineDelegatesTicksAndTaskIdsToItsSink() {
    long before = sink.ticks.get();

    long ticks = engine.currentTicks();
    engine.setCurrentTaskId(9);

    assertEquals(before + 1, ticks);
    assertEquals(Collections.singletonList(9), sink.taskIds);
  }

  @Test
  void sampledRootGetsATraceStateOfTheEngine() {
    LogicalTraceState state = engine.sampleRoot(77L);

    assertNotNull(state);
    states.add(state);
    assertEquals(77L, state.localRootSpanId);
  }

  @Test
  void sweepEndsATraceThatNeverFinishedOnceItsTtlPassed() throws Exception {
    LogicalTraceState leaked = newTrace(43L, System.nanoTime() + 1_000_000L, 2000);
    assertEquals(2, LogicalTasks.liveTraces());

    engine.startSweep();
    long deadline = System.nanoTime() + SECONDS.toNanos(30);
    while (LogicalTasks.liveTraces() > 1 && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }

    assertEquals(1, LogicalTasks.liveTraces(), "the sweep of the engine ended the leaked trace");
    assertFalse(leaked.emitRoot(8L, "late", 0, 60L));
  }

  @Test
  void hooksOfAnEngineWithoutThreadHooksAreNoOps() {
    LogicalTasks.install(new LogicalTasks(sink, 1.0, 2000, TTL));

    LogicalTasks.onMount();
    LogicalTasks.beforeUnmount();
    LogicalTasks.onUnmount();
    LogicalTasks.endWait(trace.rootTask());
    assertNull(LogicalTasks.beginWait());
    assertTrue(hooks.calls.isEmpty());
  }

  @Test
  void unmountHooksReachTheThreadHooksOfTheEngine() {
    LogicalTasks.beforeUnmount();
    LogicalTasks.onUnmount();
    LogicalTasks.onMount();
    LogicalTasks.endWait(trace.rootTask());

    assertEquals(Arrays.asList("beforeUnmount", "unmount", "mount", "endWait"), hooks.calls);
  }

  @Test
  void hooksThatOverrideNothingKeepTheDefaults() {
    LogicalTasks.ThreadHooks bare =
        new LogicalTasks.ThreadHooks() {
          @Override
          public void onMount() {}

          @Override
          public void onUnmount() {}

          @Override
          public LogicalTask completingTask(LogicalTraceState trace) {
            return null;
          }

          @Override
          public LogicalTask beginWait() {
            return null;
          }

          @Override
          public void endWait(LogicalTask waiting) {}
        };
    engine.bindThreadHooks(bare);
    AgentSpan callSpan = span(CALL_SPAN, trace);
    LogicalTasks.forkClientCall(callSpan, BOUNDED);

    bare.beforeUnmount();
    bare.splitOpenSegment(trace.rootTask(), 1L, null);
    LogicalTasks.closeClientCall(trace, CALL_SPAN);

    assertNull(bare.openSegmentTask());
    assertFalse(bare.endCallerWait(trace.rootTask()));
    assertNull(bare.reattachingTask(Context.root(), trace));
    assertNull(LogicalTasks.enterPark());
    assertEquals(1, sink.tasks.size(), "the call is recorded without an issuer wait");
  }

  @Test
  void coroutineDispatcherUnitsRunInlineOnlyInTheCoroutinesPackage() throws Exception {
    for (String name :
        new String[] {
          "DispatchedContinuation",
          "CancellableContinuationImpl",
          "LimitedDispatcher",
          "LimitedDispatcher$Worker"
        }) {
      assertTrue(
          LogicalTasks.runsInline(Class.forName("kotlinx.coroutines." + name)),
          name + " is a unit");
    }
    assertFalse(LogicalTasks.runsInline(Class.forName("kotlinx.coroutines.Unrelated")));
    assertFalse(
        LogicalTasks.runsInline(DispatchedContinuation.class), "the package must be coroutines'");
    assertFalse(LogicalTasks.runsInline(LogicalTasksClientCallForkedTest.class));
  }

  @Test
  void poolOfAThreadIsItsNameWithoutTheIndexAndVirtualThreadsShareTheCarrierPool()
      throws Exception {
    assertEquals("cpu-intensive-", LogicalTasks.poolIdOf(new Thread(() -> {}, "cpu-intensive-3")));
    assertEquals("main", LogicalTasks.poolIdOf(new Thread(() -> {}, "main")));
    assertEquals("", LogicalTasks.poolIdOf(new Thread(() -> {}, "123")));

    Optional<ExecutorService> virtualThreads = ThreadSupport.newVirtualThreadPerTaskExecutor();
    assumeTrue(virtualThreads.isPresent(), "virtual threads need JDK 21+");
    ExecutorService executor = virtualThreads.get();
    try {
      Callable<String> pool = () -> LogicalTasks.poolIdOf(Thread.currentThread());
      LogicalTasks.onCarrier(null);
      assertEquals(LogicalTasks.VIRTUAL_THREAD_SCHEDULER, executor.submit(pool).get());
      LogicalTasks.onCarrier(new Thread(() -> {}, "ForkJoinPool-1-worker-3"));
      LogicalTasks.onCarrier(new Thread(() -> {}, "other-9"));
      assertEquals(
          "ForkJoinPool-1-worker-", executor.submit(pool).get(), "the first carrier names");
    } finally {
      executor.shutdownNow();
    }
  }

  private LogicalTask attachedTask(AgentSpan span) {
    try (ContextScope ignored = Context.root().with(SPAN_KEY, span).attach()) {
      return LogicalTasks.currentTask();
    }
  }

  private static LogicalTask recordedChild(LogicalTask parent) {
    LogicalTask child = LogicalTask.pendingChild(parent, 20L);
    child.describeAs("child");
    return child;
  }

  private static <T> T attachedOnOtherThread(AgentSpan span, Callable<T> action) throws Exception {
    return onOtherThread(() -> {
      try (ContextScope ignored = Context.root().with(SPAN_KEY, span).attach()) {
        return action.call();
      }
    });
  }

  private static <T> T onOtherThread(Callable<T> action) throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      return pool.submit(action).get(10, SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  private static AgentSpan span(long spanId, LogicalTraceState state) {
    return TestSpans.span(spanId, state);
  }

  /** A continuation carrying {@code task}. */
  private static final class CarriedTask implements ContextContinuation, LogicalTask.Holder {
    final LogicalTask task;

    CarriedTask(LogicalTask task) {
      this.task = task;
    }

    @Override
    public LogicalTask logicalTask() {
      return task;
    }

    @Override
    public Context taskContext() {
      return Context.root().with(LogicalTask.CONTEXT_KEY, task);
    }

    @Override
    public ContextScope resumeForDispatch() {
      return NoopScope.INSTANCE;
    }

    @Override
    public ContextScope resume() {
      throw new UnsupportedOperationException();
    }

    @Override
    public Context context() {
      return Context.root();
    }

    @Override
    public ContextContinuation hold() {
      return this;
    }

    @Override
    public void release() {}
  }
}

/** Not a coroutine dispatcher unit: the name matches, the package does not. */
final class DispatchedContinuation {}
