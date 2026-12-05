package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextHandle;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.LogicalTraceState;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.ScopeManagerTestBridge;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.RecordingSink;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.SinkIntegration;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.TaskEvent;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.List;
import java.util.concurrent.CountDownLatch;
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
  void typeNamesTheComponentTheBoundAndTheService() {
    assertEquals("remote:test-client:bounded:db", TYPE);
    assertEquals("remote:okhttp:bounded:", LogicalTasks.boundedCallType("okhttp", null));
  }

  @Test
  void synchronousCallSplitsTheCallersSegmentAndCompletesItAtTheFinish() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();

    LogicalTasks.forkClientCall(client, TYPE);
    sink.ticks.addAndGet(1000); // the call takes time
    client.finish();
    scope.close();
    root.finish();

    long[] fork = edge(FORK);
    int call = (int) fork[2];
    assertEquals(ROOT, fork[1], "forked by the issuing task");
    long[] complete = edge(COMPLETE);
    assertEquals(call, complete[1], "the call completes ...");
    assertEquals(ROOT, complete[2], "... the issuing task");
    List<TaskEvent> segments = sink.segmentsOf(ROOT);
    assertEquals(2, segments.size(), "the root's segment is split around the call");
    assertTrue(segments.get(0).endTicks <= fork[4], "the first piece ends where the call began");
    assertTrue(segments.get(0).endTicks < complete[4], "the call's window is a gap");
    assertTrue(complete[4] < segments.get(1).startTicks, "the task runs again after the edge");
    List<TaskEvent> marker = sink.segmentsOf(call);
    assertEquals(1, marker.size(), "the call is recorded by one marker segment");
    assertEquals(TYPE, marker.get(0).taskType);
    assertTrue(marker.get(0).startTicks > complete[4], "the marker follows the edge");
  }

  @Test
  void forkOfACallIsStampedAtTheStartOfTheCallNotWhenItCloses() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();

    LogicalTasks.forkClientCall(client, TYPE);
    long callStart = LogicalTasks.openClientCall(client).forkTicks();
    sink.ticks.addAndGet(1000); // the call takes time
    client.finish();
    scope.close();
    root.finish();

    long[] fork = edge(FORK);
    long[] complete = edge(COMPLETE);
    assertEquals(callStart, fork[4], "the FORK carries the tick the call began at");
    assertTrue(complete[4] - fork[4] >= 1000, "the call's window is not empty");
  }

  @Test
  void forkOfACallClosedByAnotherThreadIsStampedAtTheStartOfTheCall() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();

    LogicalTasks.forkClientCall(client, TYPE);
    long callStart = LogicalTasks.openClientCall(client).forkTicks();
    sink.ticks.addAndGet(1000);
    runOnOtherThread(client::finish);
    scope.close();
    root.finish();

    assertEquals(callStart, edge(FORK)[4], "an asynchronous client's call keeps its start too");
  }

  @Test
  void forkOfACallThatRecordsASegmentBeforeItClosesIsStampedAtTheStartOfTheCall() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();
    LogicalTasks.forkClientCall(client, TYPE);
    LogicalTask call = LogicalTasks.openClientCall(client);
    long callStart = call.forkTicks();
    sink.ticks.addAndGet(1000);

    try (ContextScope delivery = attachRemoteCall(client, call)) {
      sink.ticks.addAndGet(10); // a callback of the call runs: its first segment sends the FORK
    }
    assertEquals(1, sink.edgesOfKind(FORK), "sent with the first segment, before the close");
    client.finish();
    scope.close();
    root.finish();

    assertEquals(callStart, edge(FORK)[4], "the late send does not move the FORK");
    assertEquals(1, sink.edgesOfKind(FORK), "the close does not send it again");
  }

  @Test
  void sinkThatCannotKeepAnEdgeTickGetsTheForkAtTheStartOfTheCall() {
    sink.edgeTicks = false;
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();

    LogicalTasks.forkClientCall(client, TYPE);
    assertEquals(1, sink.edgesOfKind(FORK), "sent at once: a late stamp would empty the window");
    sink.ticks.addAndGet(1000);
    client.finish();
    scope.close();
    root.finish();

    assertEquals(1, sink.edgesOfKind(FORK));
    assertTrue(edge(COMPLETE)[4] - edge(FORK)[4] >= 1000, "the call's window is not empty");
  }

  @Test
  void unrelatedScopeSwapsOfTheIssuingThreadDuringTheCallGiveItNoEdge() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();
    ContextScope inCall = tracer.activateSpan(client); // a synchronous client keeps its span active
    LogicalTasks.forkClientCall(client, TYPE);

    for (int i = 0; i < 3; i++) {
      ContextHandle saved = scopeManager.swap(Context.root());
      scopeManager.swap(saved);
    }

    assertEquals(0, sink.edgesOfKind(COMPLETE), "a swap that is no wake explains nothing");
    inCall.close();
    client.finish();
    scope.close();
    root.finish();
    assertEquals(
        0, sink.edgesOfKind(COMPLETE), "the thread left its segment: the wait was not observed");
  }

  @Test
  void callCompletesItsCallerOnceAtTheFinishAndLaterSwapsAddNoEdge() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextHandle before = scopeManager.swap(Context.root());
    scopeManager.swap(before);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();
    ContextScope inCall = tracer.activateSpan(client);
    LogicalTasks.forkClientCall(client, TYPE);

    assertEquals(0, sink.edgesOfKind(COMPLETE), "nothing before the call closes");
    inCall.close();
    client.finish();
    assertEquals(1, sink.edgesOfKind(COMPLETE), "one edge, when the call closes");
    for (int i = 0; i < 3; i++) {
      ContextHandle saved = scopeManager.swap(Context.root());
      scopeManager.swap(saved);
    }
    scope.close();
    root.finish();

    assertEquals(1, sink.edgesOfKind(COMPLETE), "the closed call completes its caller once");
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
  void callFinishedByAnotherThreadRunningTheCallersTaskIsNotSplit() throws Exception {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();
    CountDownLatch running = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    // the other thread runs the root's task from before the call: it never blocked in the call
    Thread other =
        new Thread(
            () -> {
              try (ContextScope ignored = tracer.activateSpan(root)) {
                running.countDown();
                finish.await();
                client.finish();
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            "cpa-client-other");
    other.start();
    running.await();

    LogicalTasks.forkClientCall(client, TYPE);
    finish.countDown();
    other.join();
    scope.close();
    root.finish();

    assertEquals(null, failure.get());
    assertEquals(
        0, sink.edgesOfKind(COMPLETE), "a thread that did not issue the call is not split");
    assertEquals(2, sink.segmentsOf(ROOT).size(), "one whole segment per thread");
  }

  @Test
  void callerThatLeftItsSegmentSinceTheCallBeganGetsNoEdge() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();
    LogicalTasks.forkClientCall(client, TYPE);

    // the thread stopped running the task and ran it again: it did not stay blocked in the call
    scope.close();
    scope = tracer.activateSpan(root);
    client.finish();
    scope.close();
    root.finish();

    assertEquals(0, sink.edgesOfKind(COMPLETE), "a wait that was not observed moves no time");
    assertEquals(2, sink.segmentsOf(ROOT).size(), "only the thread's own split");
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
    assertEquals(1, sink.edgesOfKind(COMPLETE));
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

  @Test
  void blockingWaitInsideTheCallIsCompletedByTheCallAtTheWake() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();
    ContextScope inCall = tracer.activateSpan(client);
    LogicalTasks.forkClientCall(client, TYPE);

    LogicalTask waiting = LogicalTasks.beginWait();
    sink.ticks.addAndGet(1000); // the thread blocks, then wakes
    assertTrue(
        LogicalTasks.completeWaitFromActiveCall(scopeManager.currentContext(), waiting),
        "the call ends the wait");
    LogicalTasks.endWait(waiting);
    assertTrue(
        !LogicalTasks.completeWaitFromActiveCall(scopeManager.currentContext(), waiting),
        "a call completes its issuer once");
    inCall.close();
    client.finish();
    scope.close();
    root.finish();

    int call = (int) edge(FORK)[2];
    long[] complete = edge(COMPLETE);
    assertEquals(call, complete[1]);
    assertEquals(ROOT, complete[2]);
    assertEquals(1, sink.edgesOfKind(COMPLETE), "the finish adds no second edge");
    List<TaskEvent> segments = sink.segmentsOf(ROOT);
    assertEquals(2, segments.size(), "the wait split the root's segment");
    assertTrue(segments.get(0).endTicks < complete[4], "the edge follows the wait's start");
    assertTrue(complete[4] <= segments.get(1).startTicks, "the edge precedes the next segment");
  }

  @Test
  void blockingWaitOutsideTheCallsSpanIsNotCompletedByTheCall() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    AgentSpan client = tracer.buildSpan("test", "client.op").start();
    LogicalTasks.forkClientCall(client, TYPE); // issued, but its span is not active here

    LogicalTask waiting = LogicalTasks.beginWait();
    assertTrue(
        !LogicalTasks.completeWaitFromActiveCall(scopeManager.currentContext(), waiting),
        "blocked in something else");
    LogicalTasks.endWait(waiting);
    scope.close();
    root.finish();
    client.finish();

    assertEquals(0, sink.edgesOfKind(COMPLETE));
  }

  @Test
  void deliveryOfARemoteCallResumesTheTaskThatForkedItOnce() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    Context rootContext = scopeManager.currentContext();
    LogicalTask call = LogicalTasks.forkRemoteCall(root, "remote:test:GET host");
    call.markRemoteOutput();

    try (ContextScope delivery = attachRemoteCall(root, call)) {
      sink.ticks.addAndGet(1000);
      // the callback re-enters the issuing request's context: the response resumes the root
      try (ContextScope resumed = scopeManager.attach(rootContext)) {
        sink.ticks.addAndGet(1000);
      }
      try (ContextScope resumedAgain = scopeManager.attach(rootContext)) {
        sink.ticks.addAndGet(1000);
      }
    }
    scope.close();
    root.finish();

    long[] complete = edge(COMPLETE);
    assertEquals((int) edge(FORK)[2], (int) complete[1], "the call completes ...");
    assertEquals(ROOT, complete[2], "... the task that issued it");
    assertEquals(1, sink.edgesOfKind(COMPLETE), "once per call");
    List<TaskEvent> segments = sink.segmentsOf(ROOT);
    assertTrue(segments.size() >= 2, "the root's segment restarted after the delivery");
    assertTrue(complete[4] <= segments.get(1).startTicks, "the edge precedes the resumed segment");
  }

  @Test
  void deliveryOfACallThatAnsweredNothingResumesNoTask() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    Context rootContext = scopeManager.currentContext();
    LogicalTask call = LogicalTasks.forkRemoteCall(root, "remote:test:GET host");

    try (ContextScope delivery = attachRemoteCall(root, call)) {
      try (ContextScope resumed = scopeManager.attach(rootContext)) {
        sink.ticks.addAndGet(1000);
      }
    }
    scope.close();
    root.finish();

    assertEquals(0, sink.edgesOfKind(COMPLETE), "no response was delivered yet");
  }

  /** {@link LogicalTasks#attachRemoteCall} on this tracer's scope manager, not the static one. */
  private ContextScope attachRemoteCall(AgentSpan span, LogicalTask call) {
    return scopeManager.attach(
        scopeManager.currentContext().with(span).with(LogicalTask.CONTEXT_KEY, call));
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
