package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.internal.SerializingExecutor;
import org.junit.jupiter.api.Test;

class LogicalTaskRemoteCallTest {
  private static final long TTL = SECONDS.toNanos(60);
  private static final long LRS = 42L;
  private static final String CALL = "remote:grpc:UNARY:pkg.Service/Method";

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();
  private final LogicalTraceState state =
      new LogicalTraceState(sink, LRS, System.nanoTime() + TTL, 2000, 10L);

  private LogicalTask remoteCall(LogicalTask issuer) {
    LogicalTask call = LogicalTask.pendingChild(issuer, 20L);
    call.describeRemoteCall(CALL);
    return call;
  }

  @Test
  void remoteCallIsForkedFromItsIssuerWithAnUnknownReadiness() {
    LogicalTask call = remoteCall(state.rootTask());
    call.claimPool("transport-");
    call.emitSegment(5L, 60L, 70L);

    assertTrue(call.ownsSegments());
    assertEquals(1, sink.edges.size());
    assertArrayEquals(
        new long[] {LRS, LogicalTraceState.ROOT_TASK_ID, call.id(), LogicalTaskSink.FORK},
        sink.edges.get(0));
    assertArrayEquals(
        new Object[] {LRS, 5L, call.id(), CALL, "transport-", 0L, 60L, 70L, (byte) 0},
        sink.tasks.get(0),
        "a call waits on the remote service, not in a queue: no READY_KNOWN");
  }

  @Test
  void remoteCallPastTheChildCapJoinsTheSummaryTask() {
    for (int i = 0; i < LogicalTask.MAX_CHILDREN; i++) {
      LogicalTask.pendingChild(state.rootTask(), 20L).describe(LogicalTaskRemoteCallTest.class);
    }

    LogicalTask call = remoteCall(state.rootTask());

    assertFalse(call.isInline());
    assertEquals(LogicalTask.MAX_CHILDREN + 2, call.id(), "the summary of the root's children");
    assertEquals(LogicalTask.MAX_CHILDREN + 1, sink.edges.size(), "one FORK, for the summary");
  }

  @Test
  void deliveryForkedInACallRunsAsTheCallWithItsOwnReadyTimeAndPool() {
    LogicalTask call = remoteCall(state.rootTask());
    call.claimPool("transport-");
    LogicalTask run = LogicalTask.pendingChild(call, 50L);

    run.describe(SerializingExecutor.class);
    run.claimPool("callback-");
    run.emitSegment(5L, 60L, 70L);

    assertEquals(call.id(), run.id());
    assertTrue(run.isRemoteCall());
    assertEquals(1, sink.edges.size(), "no FORK for a delivery");
    assertArrayEquals(
        new Object[] {
          LRS, 5L, call.id(), CALL, "callback-", 50L, 60L, 70L, LogicalTaskSink.READY_KNOWN
        },
        sink.tasks.get(0),
        "queued on its executor from its submission");
  }

  @Test
  void deliveryOfARunIsARunOfTheSameCall() {
    LogicalTask call = remoteCall(state.rootTask());
    LogicalTask drain = LogicalTask.pendingChild(call, 50L);
    drain.describe(SerializingExecutor.class);
    LogicalTask nested = LogicalTask.pendingChild(drain, 55L);

    nested.describe(SerializingExecutor.class);

    assertEquals(call.id(), nested.id());
    assertEquals(1, sink.edges.size());
  }

  @Test
  void otherWorkForkedInACallIsItsOwnTask() {
    LogicalTask call = remoteCall(state.rootTask());
    LogicalTask callback = LogicalTask.pendingChild(call, 50L);

    callback.describe(LogicalTaskRemoteCallTest.class);

    assertTrue(callback.id() > call.id());
    assertArrayEquals(
        new long[] {LRS, call.id(), callback.id(), LogicalTaskSink.FORK}, sink.edges.get(1));
  }

  @Test
  void deliveryTypeForkedOutsideACallIsItsOwnTask() {
    LogicalTask task = LogicalTask.pendingChild(state.rootTask(), 50L);

    task.describe(SerializingExecutor.class);

    assertTrue(task.id() > LogicalTraceState.ROOT_TASK_ID);
    assertEquals(SerializingExecutor.class.getName(), task.taskType());
    assertEquals(1, sink.edges.size(), "a FORK, as before");
  }

  @Test
  void describedTaskIsNotRenamedAsARemoteCall() {
    LogicalTask task = LogicalTask.pendingChild(state.rootTask(), 20L);
    task.describe(LogicalTaskRemoteCallTest.class);
    int id = task.id();

    task.describeRemoteCall(CALL);

    assertEquals(id, task.id());
    assertEquals(LogicalTaskRemoteCallTest.class.getName(), task.taskType());
    assertTrue(task.readyKnown());
    assertEquals(1, sink.edges.size());
  }

  @Test
  void requestFindsNoDemandOnlyWhenEveryRequestedMessageWasDelivered() {
    LogicalTask call = remoteCall(state.rootTask());

    assertEquals(0, call.addRemoteDemand(1), "the initial request");
    assertEquals(1, call.addRemoteDemand(2), "asked ahead of the delivery");
    call.onRemoteMessageDelivered();
    call.onRemoteMessageDelivered();
    assertEquals(1, call.addRemoteDemand(1), "one message of three is still to deliver");
    call.onRemoteMessageDelivered();
    call.onRemoteMessageDelivered();
    assertEquals(0, call.addRemoteDemand(1), "everything asked for was delivered");
  }

  @Test
  void deliveryOfARunUsesUpTheDemandOfItsCall() {
    LogicalTask call = remoteCall(state.rootTask());
    LogicalTask run = LogicalTask.pendingChild(call, 50L);
    run.describe(SerializingExecutor.class);
    call.addRemoteDemand(1);

    run.onRemoteMessageDelivered();

    assertEquals(0, call.addRemoteDemand(1), "the run's delivery was the call's");
  }

  @Test
  void deliveryNeverDrivesTheDemandBelowZero() {
    LogicalTask call = remoteCall(state.rootTask());

    call.onRemoteMessageDelivered();

    assertEquals(0, call.addRemoteDemand(1));
    assertEquals(1, call.addRemoteDemand(1), "no negative demand left from the early delivery");
  }

  @Test
  void unboundedRequestNeverHoldsTheCallForARequest() {
    LogicalTask call = remoteCall(state.rootTask());

    assertEquals(0, call.addRemoteDemand(Integer.MAX_VALUE));
    for (int i = 0; i < 5; i++) {
      call.onRemoteMessageDelivered();
    }

    assertEquals(Integer.MAX_VALUE, call.addRemoteDemand(1), "still unbounded, no overflow");
  }

  @Test
  void deliveryInATaskOfNoRemoteCallChangesNothing() {
    LogicalTask plain = LogicalTask.pendingChild(state.rootTask(), 20L);
    plain.describe(LogicalTaskRemoteCallTest.class);
    LogicalTask call = remoteCall(state.rootTask());
    call.addRemoteDemand(1);

    plain.onRemoteMessageDelivered();
    state.rootTask().onRemoteMessageDelivered();

    assertEquals(1, call.addRemoteDemand(1), "the call's demand is untouched");
  }

  @Test
  void requestAddsNoEdgeFromNoTaskAndCountsAsDemand() {
    LogicalTask call = remoteCall(state.rootTask());
    call.markRemoteOutput();
    int edges = sink.edges.size();

    LogicalTasks.onRemoteCallRequest(call, 3);

    assertEquals(edges, sink.edges.size(), "no task on this thread asks");
    assertEquals(3, call.addRemoteDemand(1), "the request still counted");
    LogicalTasks.onRemoteCallRequest(call, 0);
    assertEquals(4, call.addRemoteDemand(1), "a request of no messages adds no demand");
  }
}
