package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.netty.util.AttributeKey;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** The callbacks of the Netty client's event loop run in the CPA task of their call. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class NettyClientDeliveryForkedTest extends NettyLogicalTaskSupport {
  // by name: a test must not need the production constant to compile
  static final AttributeKey<LogicalTask> CALL_KEY =
      AttributeKey.valueOf("datadog.client.call.task");

  @Test
  void theUserHandlerRunsInTheCallTask() throws Exception {
    long trace = underRoot(this::get);

    int call = sink.taskIdsOfType(trace, callType()).get(0);
    List<Integer> responses = handler.responses();
    List<Integer> lastContents = handler.lastContents();
    assertEquals(call, responses.get(responses.size() - 1), "the response runs in the call");
    assertEquals(call, lastContents.get(lastContents.size() - 1), "the last content too");
    assertTrue(
        sink.segmentsOf(trace, call).stream().anyMatch(s -> s.thread.startsWith(LOOP)),
        "the call has event loop segments: " + sink.describe(trace));
  }

  @Test
  void aCallIsNamedAfterItsMethodAndPeerAndWaitsOnTheRemoteService() throws Exception {
    long trace = underRoot(this::get);

    List<Integer> calls = sink.taskIdsOfType(trace, callType());
    assertEquals(1, calls.size(), "one call task: " + sink.describe(trace));
    for (Seg s : sink.segmentsOf(trace, calls.get(0))) {
      assertFalse(s.readyKnown, "a call waits on the remote service, not in a queue: " + s);
    }
  }

  @Test
  void aRequestWithoutAHostHeaderIsNamedAfterTheRemoteAddress() throws Exception {
    long trace = underRoot(() -> get(false));

    assertEquals(
        1,
        sink.taskIdsOfType(trace, callType("GET", remoteAddress())).size(),
        sink.describe(trace));
  }

  @Test
  void aStageOnTheResponseIsCompletedByTheCall() throws Exception {
    long trace = underRoot(() -> get().thenApplyAsync(SAME, pool));

    int call = sink.taskIdsOfType(trace, callType()).get(0);
    assertEquals(
        Arrays.asList(edgeIntoTheStage(trace, call)),
        completeEdgesIntoStages(trace),
        "one COMPLETE edge into the stage, from the call: " + sink.edges(trace));
  }

  /** The COMPLETE edges into tasks other than the root, as {from, to} pairs. */
  private List<List<Long>> completeEdgesIntoStages(long trace) {
    List<List<Long>> stages = new ArrayList<>();
    for (List<Long> e : sink.edges(trace)) {
      if (e.get(2) == COMPLETE && e.get(1) != ROOT) {
        stages.add(e);
      }
    }
    return stages;
  }

  private List<Long> edgeIntoTheStage(long trace, int from) {
    List<List<Long>> stages = completeEdgesIntoStages(trace);
    assertEquals(1, stages.size(), "one stage edge: " + sink.edges(trace));
    return edge(from, stages.get(0).get(1).intValue(), COMPLETE);
  }

  @Test
  void noRootSegmentRunsOnTheEventLoop() throws Exception {
    long trace = underRoot(this::get);

    assertTrue(
        sink.segments(trace).stream().anyMatch(s -> s.thread.startsWith(LOOP)),
        "the event loop ran something of the trace: " + sink.describe(trace));
    for (Seg s : sink.segmentsOf(trace, ROOT)) {
      assertFalse(s.thread.startsWith(LOOP), "a root segment on the event loop: " + s);
    }
  }

  @Test
  void eachRequestOfAKeepAliveChannelRunsInItsOwnCall() throws Exception {
    long trace =
        underRoot(() -> {
          get().get(10, SECONDS);
          return get();
        });

    List<Integer> calls = sink.taskIdsOfType(trace, callType());
    assertEquals(2, calls.size(), "two call tasks: " + sink.describe(trace));
    assertEquals(
        calls,
        handler.responses().subList(handler.responses().size() - 2, handler.responses().size()),
        "each response runs in its own call: " + sink.describe(trace));
    for (Seg s : sink.segmentsOf(trace, ROOT)) {
      assertFalse(s.thread.startsWith(LOOP), "a root segment on the event loop: " + s);
    }
  }

  @Test
  void aServerThatClosesWithoutAResponseFailsTheFutureFromTheCall() throws Exception {
    serverClosesAfterHeaders = true;
    long trace = underRoot(() -> get().handleAsync(FAILURE, pool));

    int call = sink.taskIdsOfType(trace, callType()).get(0);
    assertEquals(call, handler.inactiveTask, "channelInactive runs in the call");
    assertEquals(
        Arrays.asList(edgeIntoTheStage(trace, call)),
        completeEdgesIntoStages(trace),
        "the failure completes the stage from the call: " + sink.edges(trace));
  }

  @Test
  void aFinishedCallIsNotAttachedToLaterEventsOfTheChannel() throws Exception {
    long trace = underRoot(this::get);
    loopBarrier();

    int call = sink.taskIdsOfType(trace, callType()).get(0);
    assertNull(channel.attr(CALL_KEY).get(), "the channel keeps no finished call");
    // an idle event of the pooled keep-alive channel, from the event loop like a timer's
    channel
        .eventLoop()
        .submit(() -> channel.pipeline().firstContext().fireUserEventTriggered("idle"))
        .get(10, SECONDS);
    assertNotEquals(call, handler.userEventTask, "the idle event ran as the finished call");
  }

  @Test
  void aCallClosedByTheServerIsReleasedAfterChannelInactive() throws Exception {
    serverClosesAfterHeaders = true;
    underRoot(() -> get().handleAsync(FAILURE, pool));
    loopBarrier();

    assertNull(channel.attr(CALL_KEY).get(), "the channel keeps no finished call");
  }

  @Test
  void aVirtualThreadRootForksAndJoinsTheCall() throws Exception {
    Method startVirtual = null;
    try {
      startVirtual = Thread.class.getMethod("startVirtualThread", Runnable.class);
    } catch (NoSuchMethodException e) {
      Assumptions.abort("virtual threads need JDK 21");
    }
    CompletableFuture<Long> traceId = new CompletableFuture<>();
    startVirtual.invoke(
        null,
        (Runnable)
            () -> {
              try {
                traceId.complete(underRoot(() -> get().thenApplyAsync(SAME, pool)));
              } catch (Throwable t) {
                traceId.completeExceptionally(t);
              }
            });
    long trace = traceId.get(20, SECONDS);

    List<Integer> calls = sink.taskIdsOfType(trace, callType());
    assertEquals(1, calls.size(), "one call task: " + sink.describe(trace));
    int call = calls.get(0);
    assertTrue(forkedFromRoot(trace, call), "forked from the virtual thread: " + sink.edges(trace));
    assertEquals(
        Arrays.asList(edgeIntoTheStage(trace, call)),
        completeEdgesIntoStages(trace),
        "the stage the virtual thread waits for is completed by the call: " + sink.edges(trace));
    for (Seg s : sink.segmentsOf(trace, ROOT)) {
      assertFalse(s.thread.startsWith(LOOP), "a root segment on the event loop: " + s);
    }
  }
}
