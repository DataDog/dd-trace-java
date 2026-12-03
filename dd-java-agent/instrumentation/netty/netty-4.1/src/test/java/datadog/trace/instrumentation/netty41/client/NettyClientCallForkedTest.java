package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.netty.util.AttributeKey;
import java.util.List;
import org.junit.jupiter.api.Test;

/** One CPA remote call task per HTTP request of the Netty client, forked at the request write. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class NettyClientCallForkedTest extends NettyLogicalTaskSupport {
  // by name: a test must not need the production constant to compile
  static final AttributeKey<LogicalTask> CALL_KEY =
      AttributeKey.valueOf("datadog.client.call.task");

  @Test
  void aRequestGetsARemoteCallTaskForkedFromTheIssuer() throws Exception {
    long trace = underRoot(this::get);

    LogicalTask call = channel.attr(CALL_KEY).get();
    assertNotNull(call, "the channel keeps the call of the request in flight");
    assertTrue(call.isRemoteCall(), "a remote call task");
    boolean forkedByAnEdge = false;
    for (List<Long> e : sink.edges(trace)) {
      forkedByAnEdge |= e.get(1) == call.id() && e.get(2) == FORK;
    }
    assertTrue(forkedByAnEdge, "a FORK edge into the call: " + sink.edges(trace));
    assertTrue(
        forkedFromRoot(trace, call.id()),
        "forked, through the write task, from the issuer: " + sink.edges(trace));
  }

  @Test
  void eachRequestOfAChannelForksItsOwnCall() throws Exception {
    underRoot(this::get);
    LogicalTask first = channel.attr(CALL_KEY).get();
    underRoot(this::get);
    LogicalTask second = channel.attr(CALL_KEY).get();

    assertNotNull(first);
    assertNotNull(second);
    assertNotSame(first, second, "the second request replaced the call of the first");
  }

  @Test
  void aRequestOfAnUnsampledRootGetsNoTaskAndNoSlot() throws Exception {
    LogicalTasks unsampled = new LogicalTasks(sink, 0.0, 5000, SECONDS.toNanos(60));
    LogicalTasks.install(unsampled);
    engine = unsampled;

    underRoot(this::get);

    assertTrue(sink.typesSeen().isEmpty(), "segments: " + sink.typesSeen());
    assertTrue(sink.allEdges().isEmpty(), "edges: " + sink.allEdges());
    assertFalse(channel.hasAttr(CALL_KEY), "no slot is created for an unsampled request");
  }

  @Test
  void aChannelReusedByAnUnsampledRequestClearsTheSlotOfTheEarlierCall() throws Exception {
    long trace = underRoot(this::get);
    LogicalTask call = channel.attr(CALL_KEY).get();
    assertNotNull(call, "the sampled request set the slot");
    int segmentsBefore = sink.segmentsOf(trace, call.id()).size();

    LogicalTasks unsampled = new LogicalTasks(sink, 0.0, 5000, SECONDS.toNanos(60));
    LogicalTasks.install(unsampled);
    engine = unsampled;
    underRoot(this::get);

    assertNull(channel.attr(CALL_KEY).get(), "the unsampled request cleared the slot");
    assertEquals(
        segmentsBefore,
        sink.segmentsOf(trace, call.id()).size(),
        "the stale call runs nothing: " + sink.describe(trace));
  }

  @Test
  void anAwsRequestClearsTheSlotOfTheEarlierCall() throws Exception {
    long trace = underRoot(this::get);
    LogicalTask call = channel.attr(CALL_KEY).get();
    assertNotNull(call, "the first request set the slot");
    int segmentsBefore = sink.segmentsOf(trace, call.id()).size();

    underRoot(() -> getWithHeader("amz-sdk-invocation-id", "invocation"));
    loopBarrier();

    assertNull(channel.attr(CALL_KEY).get(), "the AWS request left the call of the one before");
    assertEquals(
        segmentsBefore,
        sink.segmentsOf(trace, call.id()).size(),
        "the stale call runs nothing: " + sink.describe(trace));
  }
}
