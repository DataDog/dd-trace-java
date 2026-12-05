package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A client span that forks a bounded call (a WebClient or Play-WS call) and issues its request over
 * Netty gets one remote call: the exact one of the Netty adapter replaces the bounded one.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class NettyBoundedCallForkedTest extends NettyLogicalTaskSupport {
  private static final String BOUNDED =
      LogicalTasks.boundedCallType("spring-webflux-client", "svc");

  /**
   * Runs a request under a sampled root and a client span with a bounded call; returns the trace.
   */
  // the tick the bounded call of the last clientCall began at
  private long callStart;

  private long clientCall(boolean overNetty) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      AgentSpan client = startSpan("test", "http.request");
      LogicalTasks.forkClientCall(client, BOUNDED);
      callStart = LogicalTasks.openClientCall(client).forkTicks();
      try (ContextScope inClient = activateSpan(client)) {
        if (overNetty) {
          get().get(10, SECONDS);
        }
      } finally {
        client.finish();
      }
    }
    sink.awaitQuiet();
    root.finish();
    return root.getSpanId();
  }

  private List<String> remoteTypes(long trace) {
    List<String> types = new ArrayList<>();
    for (Seg s : sink.segments(trace)) {
      if (s.type.startsWith(LogicalTasks.REMOTE_CALL_PREFIX) && !types.contains(s.type)) {
        types.add(s.type);
      }
    }
    return types;
  }

  @Test
  void theExactCallOfNettyReplacesTheBoundedCallOfTheClientSpan() throws Exception {
    long trace = clientCall(true);

    List<String> remote = remoteTypes(trace);
    assertEquals(1, remote.size(), "one remote call: " + remote + " " + sink.describe(trace));
    assertEquals(callType(), remote.get(0), "the exact call: " + sink.describe(trace));
    // a dropped call leaves no FORK edge into a task that has no segment
    for (List<Long> e : sink.edges(trace)) {
      if (e.get(2) == FORK) {
        assertFalse(
            sink.segmentsOf(trace, e.get(1).intValue()).isEmpty(),
            "FORK into a task that never ran: " + sink.describe(trace));
      }
    }
  }

  @Test
  void aBoundedCallWithNoNettyRequestIsStillRecorded() throws Exception {
    long trace = clientCall(false);

    List<String> remote = remoteTypes(trace);
    assertEquals(1, remote.size(), "the bounded call: " + remote + " " + sink.describe(trace));
    assertEquals(BOUNDED, remote.get(0));
    int call = sink.taskIdsOfType(trace, BOUNDED).get(0);
    boolean forked = false;
    for (List<Long> e : sink.edges(trace)) {
      forked |= e.get(1) == call && e.get(2) == FORK;
    }
    assertTrue(forked, "its FORK edge is sent when it closes: " + sink.describe(trace));
    assertEquals(
        callStart,
        sink.forkTick(trace, call),
        "stamped with the tick the call began at: " + sink.describe(trace));
  }
}
