package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The per-trace bookkeeping of {@link LogicalTraceState} and the state flags of {@link
 * LogicalTask}.
 */
class LogicalTaskLifecycleTest {
  private static final long TTL = SECONDS.toNanos(60);
  private static final long LRS = 42L;
  private static final String BOUNDED = "remote:http:bounded:svc";

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();

  private LogicalTraceState trace(int budget) {
    return new LogicalTraceState(sink, LRS, System.nanoTime() + TTL, budget, 10L);
  }

  private static LogicalTask recordedChild(LogicalTask parent, String type) {
    LogicalTask child = LogicalTask.pendingChild(parent, 20L);
    child.describeAs(type);
    return child;
  }

  @Test
  void openCallsAreTrackedBySpanIdAndRemovedOnce() {
    LogicalTraceState state = trace(2000);
    LogicalTask call = recordedChild(state.rootTask(), "call");

    assertNull(state.openCall(7L), "no call was ever added");
    assertFalse(state.hasOpenCall(7L));
    assertNull(state.removeOpenCall(7L));

    state.addOpenCall(7L, call);
    state.addOpenCall(9L, call);

    assertTrue(state.hasOpenCall(7L));
    assertSame(call, state.openCall(7L));
    assertFalse(state.hasOpenCall(8L), "another span has no call");
    assertNull(state.openCall(8L));
    assertSame(call, state.removeOpenCall(7L));
    assertFalse(state.hasOpenCall(7L));
    assertNull(state.removeOpenCall(7L), "a call is removed once");
    assertTrue(state.hasOpenCall(9L), "removing one span's call keeps the others");
  }

  @Test
  void eventsOutsideThePackageSpendTheTaskBudget() {
    LogicalTraceState state = trace(3);

    assertTrue(state.tryEmitEvent());
    assertTrue(state.tryEmitEvent());
    assertFalse(state.tryEmitEvent(), "the last slot is reserved for the root anchor");

    assertTrue(state.budgetExhausted());
    assertEquals(1, state.budget.get(), "the refused call gives its slot back");
    assertNotEquals(0L, state.truncatedAtTicks(), "the first refusal is stamped");
  }

  @Test
  void rootFinishEndsTheTraceAndTheInlineViewReportsTheRootId() {
    LogicalTraceState state = trace(2000);
    LogicalTask view = state.rootInlineView();

    assertFalse(state.isEnded());
    assertTrue(view.isInline());
    assertEquals(LogicalTraceState.ROOT_TASK_ID, view.id());
    assertSame(state.rootTask(), view.recorded());
    assertSame(state.rootTask(), view.parent);

    assertTrue(state.emitRoot(7L, "op", 0, 50L));

    assertTrue(state.isEnded());
  }

  @Test
  void edgeKeepsItsTickOnlyForASinkThatCarriesIt() {
    sink.keepsEdgeTicks = true;
    LogicalTraceState state = trace(2000);

    assertTrue(state.sinkSupportsEdgeTicks());
    state.emitEdge(1, 2, LogicalTaskSink.FORK, 77L);
    state.emitEdge(1, 3, LogicalTaskSink.FORK, 0L);
    state.emitEdge(1, 4, LogicalTaskSink.FORK, -5L);

    assertEquals(3, sink.edges.size());
    assertArrayEquals(new long[] {LRS, 1, 2, LogicalTaskSink.FORK}, sink.edges.get(0));
    assertEquals(77L, (long) sink.edgeTicks.get(0));
    assertEquals(-1L, (long) sink.edgeTicks.get(1), "a tick of 0 is now");
    assertEquals(-1L, (long) sink.edgeTicks.get(2), "so is a negative one");
  }

  @Test
  void sinkWithoutEdgeTicksIsNotAskedToKeepThem() {
    assertFalse(trace(2000).sinkSupportsEdgeTicks());
  }

  @Test
  void edgeByCompleterSpendsBudgetAndDropsSelfEdgesLikeAnyEdge() {
    LogicalTraceState state = trace(3);

    state.emitEdgeByCompleter(5, 5, LogicalTaskSink.COMPLETE);
    state.emitEdgeByCompleter(5, 5, LogicalTaskSink.JOIN_AND);
    assertTrue(sink.edges.isEmpty(), "a self edge links no two tasks");
    assertEquals(3, state.budget.get(), "and spends nothing");

    state.emitEdgeByCompleter(2, 5, LogicalTaskSink.COMPLETE);
    state.emitEdgeByCompleter(6, 6, LogicalTaskSink.JOIN_OR);
    assertEquals(2, sink.edges.size(), "a JOIN_OR self edge is kept");
    assertArrayEquals(new long[] {LRS, 2, 5, LogicalTaskSink.COMPLETE}, sink.edges.get(0));
    assertArrayEquals(new long[] {LRS, 6, 6, LogicalTaskSink.JOIN_OR}, sink.edges.get(1));

    state.emitEdgeByCompleter(2, 7, LogicalTaskSink.COMPLETE);
    assertEquals(2, sink.edges.size(), "the budget refused the third");
    assertTrue(state.budgetExhausted());
  }

  @Test
  void deferredForkIsSentWithTheTickOfTheForkWhenTheSinkKeepsIt() {
    sink.keepsEdgeTicks = true;
    LogicalTraceState state = trace(2000);
    LogicalTask call = LogicalTask.pendingChild(state.rootTask(), 20L);

    call.describeBoundedCall(BOUNDED);

    assertTrue(call.ownsSegments());
    assertTrue(call.isRemoteCall());
    assertFalse(call.readyKnown(), "a call waits on the remote service, not in a queue");
    assertTrue(sink.edges.isEmpty(), "the FORK edge is held back");

    call.emitDeferredFork();
    call.emitDeferredFork();

    assertEquals(1, sink.edges.size(), "the held back edge is sent once");
    assertArrayEquals(
        new long[] {LRS, LogicalTraceState.ROOT_TASK_ID, call.id(), LogicalTaskSink.FORK},
        sink.edges.get(0));
    assertEquals(20L, (long) sink.edgeTicks.get(0), "stamped with the tick of the fork");
  }

  @Test
  void sinkThatCannotKeepTicksGetsTheForkAtOnce() {
    LogicalTraceState state = trace(2000);
    LogicalTask call = LogicalTask.pendingChild(state.rootTask(), 20L);

    call.describeBoundedCall(BOUNDED);
    call.emitDeferredFork();

    assertEquals(1, sink.edges.size(), "a late stamp would move the call's start to its end");
    assertEquals(-1L, (long) sink.edgeTicks.get(0));
  }

  @Test
  void deferredForkIsSentWhenTheCallRecordsItsFirstSegment() {
    sink.keepsEdgeTicks = true;
    LogicalTraceState state = trace(2000);
    LogicalTask call = LogicalTask.pendingChild(state.rootTask(), 20L);
    call.describeBoundedCall(BOUNDED);

    call.emitSegment(5L, 60L, 70L);

    assertEquals(1, sink.edges.size());
    assertEquals(1, sink.tasks.size());
  }

  @Test
  void supersededCallEmitsNothing() {
    sink.keepsEdgeTicks = true;
    LogicalTraceState state = trace(2000);
    LogicalTask call = LogicalTask.pendingChild(state.rootTask(), 20L);
    call.describeBoundedCall(BOUNDED);
    call.markBoundedCall();

    call.supersede();
    call.emitDeferredFork();

    assertTrue(sink.edges.isEmpty(), "the held back FORK edge is never sent");
    assertTrue(call.isRemoteClosed());
    assertNull(call.issuerThread());
  }

  @Test
  void describeIsOnlyTheFirstNamingOfATask() {
    LogicalTraceState state = trace(2000);
    LogicalTask task = LogicalTask.pendingChild(state.rootTask(), 20L);

    task.describeAs("first");
    int id = task.id();
    task.describeAs("second");
    task.describeRemoteCall(BOUNDED);
    task.describeBoundedCall(BOUNDED);

    assertEquals("first", task.taskType());
    assertEquals(id, task.id());
    assertEquals(1, sink.edges.size(), "one FORK for the one recording");
    assertFalse(task.isRemoteCall());
  }

  @Test
  void issuerOfACallIsTheThreadThatMarkedItUntilCleared() throws Exception {
    LogicalTraceState state = trace(2000);
    LogicalTask call = recordedChild(state.rootTask(), "call");

    assertNull(call.issuerThread());
    call.markBoundedCall();
    assertSame(Thread.currentThread(), call.issuerThread());
    AtomicReference<Thread> marker = new AtomicReference<>();
    LogicalTask other = recordedChild(state.rootTask(), "other");
    Thread thread =
        new Thread(() -> {
          other.markBoundedCall();
          marker.set(other.issuerThread());
        });
    thread.start();
    thread.join();

    assertSame(thread, marker.get());
    call.clearIssuer();
    assertNull(call.issuerThread());
  }

  @Test
  void callCompletesItsIssuerOnceAndBlocksAndWakesInPairs() {
    LogicalTraceState state = trace(2000);
    LogicalTask call = recordedChild(state.rootTask(), "call");

    assertTrue(call.claimCallerEdge());
    assertFalse(call.claimCallerEdge(), "one completion per call");

    assertFalse(call.takeBlocked(), "never blocked");
    call.markBlocked();
    assertTrue(call.takeBlocked());
    assertFalse(call.takeBlocked(), "a block ends once");
  }

  @Test
  void taskKnowsItsIssuerForkTickPoolAndTrace() {
    LogicalTraceState state = trace(2000);
    LogicalTask child = LogicalTask.pendingChild(state.rootTask(), 33L);
    child.describeAs("child");

    assertSame(state.rootTask(), child.issuer());
    assertNull(state.rootTask().issuer());
    assertEquals(33L, child.forkTicks());
    assertSame(state, child.trace());
    assertNull(child.poolId());
    child.claimPool("workers-");
    child.claimPool("later-");
    assertEquals("workers-", child.poolId(), "the first pool stays");
  }

  @Test
  void callMarkerIsAOneTickSegmentOfTheCall() {
    LogicalTraceState state = trace(2000);
    LogicalTask call = recordedChild(state.rootTask(), "remote:x");
    call.claimPool("pool-");

    call.emitCallMarker(5L);

    assertEquals(1, sink.tasks.size());
    Object[] event = sink.tasks.get(0);
    assertEquals(5L, event[1]);
    assertEquals(call.id(), event[2]);
    assertEquals("remote:x", event[3]);
    assertEquals("pool-", event[4]);
    assertEquals((long) event[6] + 1, (long) event[7], "the marker lasts one tick");
  }

  @Test
  void forkedThroughFollowsTheParentsUpTheChain() {
    LogicalTraceState state = trace(2000);
    LogicalTask first = recordedChild(state.rootTask(), "first");
    LogicalTask second = recordedChild(first, "second");
    LogicalTask sibling = recordedChild(state.rootTask(), "sibling");

    assertTrue(second.isForkedThrough(first));
    assertTrue(second.isForkedThrough(state.rootTask()), "through the task that forked its parent");
    assertFalse(second.isForkedThrough(sibling));
    assertFalse(second.isForkedThrough(second), "a task is not forked through itself");
    assertFalse(state.rootTask().isForkedThrough(first));
  }

  @Test
  void remoteCallOfATaskIsItselfOnlyForACall() {
    LogicalTraceState state = trace(2000);
    LogicalTask call = LogicalTask.pendingChild(state.rootTask(), 20L);
    call.describeRemoteCall(BOUNDED);
    LogicalTask plain = recordedChild(state.rootTask(), "plain");

    assertSame(call, call.remoteCallTask());
    assertNull(plain.remoteCallTask());
    assertNull(state.rootTask().remoteCallTask());
  }

  @Test
  void remoteDemandSaturatesAtUnboundedAndNeverDrainsThere() {
    LogicalTraceState state = trace(2000);
    LogicalTask call = LogicalTask.pendingChild(state.rootTask(), 20L);
    call.describeRemoteCall(BOUNDED);

    assertEquals(0, call.addRemoteDemand(2));
    call.onRemoteMessageDelivered();
    assertEquals(1, call.addRemoteDemand(1), "one of two asked messages was delivered");
    assertEquals(2, call.addRemoteDemand(Integer.MAX_VALUE), "the sum saturates");
    assertEquals(Integer.MAX_VALUE, call.addRemoteDemand(1));
    call.onRemoteMessageDelivered();
    assertEquals(Integer.MAX_VALUE, call.addRemoteDemand(1), "unbounded demand is never used up");
  }

  @Test
  void deliveryOfAnIdleCallDrainsNothingAndATaskOfNoCallIsUnaffected() {
    LogicalTraceState state = trace(2000);
    LogicalTask call = LogicalTask.pendingChild(state.rootTask(), 20L);
    call.describeRemoteCall(BOUNDED);
    LogicalTask plain = recordedChild(state.rootTask(), "plain");

    call.onRemoteMessageDelivered();
    plain.onRemoteMessageDelivered();

    assertEquals(0, call.addRemoteDemand(1), "no demand went negative");
    assertFalse(call.hasRemoteOutput());
    call.markRemoteOutput();
    call.markRemoteOutput();
    assertTrue(call.hasRemoteOutput());
  }

  @Test
  void closingACallOfASummaryCountsItOnTheSummary() {
    LogicalTraceState state = trace(10_000);
    for (int i = 0; i < LogicalTask.MAX_CHILDREN; i++) {
      LogicalTask.pendingChild(state.rootTask(), 0L).resolve("child");
    }
    LogicalTask member = LogicalTask.pendingChild(state.rootTask(), 5L);
    member.describeRemoteCall(BOUNDED);
    LogicalTask direct = LogicalTask.pendingChild(state.rootTask(), 6L);
    direct.resolve("direct");

    assertFalse(member.isRemoteClosed());
    member.markRemoteClosed();
    direct.markRemoteClosed();

    assertTrue(member.isRemoteClosed());
    assertTrue(direct.isRemoteClosed());
  }

  @Test
  void nestedRunOfATaskOutsideASummaryChangesNothing() {
    LogicalTraceState state = trace(2000);
    LogicalTask task = recordedChild(state.rootTask(), "task");
    int events = sink.tasks.size();

    task.onNestedRun(5L, 60L);

    assertEquals(events, sink.tasks.size());
  }

  @Test
  void toStringNamesTheTraceTheIdAndTheType() {
    LogicalTraceState state = trace(2000);
    LogicalTask task = recordedChild(state.rootTask(), "my.Type");

    assertEquals("LogicalTask{" + LRS + "/" + task.id() + " my.Type}", task.toString());
  }
}
