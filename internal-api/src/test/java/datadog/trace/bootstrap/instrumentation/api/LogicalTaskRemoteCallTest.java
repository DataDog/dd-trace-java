package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
  void remoteCallPastTheChildCapRunsInline() {
    for (int i = 0; i < LogicalTask.MAX_CHILDREN; i++) {
      LogicalTask.pendingChild(state.rootTask(), 20L).describe(LogicalTaskRemoteCallTest.class);
    }

    LogicalTask call = remoteCall(state.rootTask());

    assertTrue(call.isInline());
    assertEquals(LogicalTraceState.ROOT_TASK_ID, call.id());
    assertEquals(LogicalTask.MAX_CHILDREN, sink.edges.size(), "no FORK for the inline call");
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
}
