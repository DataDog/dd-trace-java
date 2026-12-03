package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.AttributeKey;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** One CPA remote call task per HTTP request of the Netty client, forked at the request write. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class NettyClientCallForkedTest extends NettyLogicalTaskSupport {
  // by name: a test must not need the production constant to compile
  static final AttributeKey<LogicalTask> CALL_KEY =
      AttributeKey.valueOf("datadog.client.call.task");

  /**
   * Runs a GET under a sampled root and returns the call the channel kept while it was in flight
   * (the server answers late), in {@code inFlight}; the call is released when the response ends.
   */
  long getUnderRoot(AtomicReference<LogicalTask> inFlight) throws Exception {
    serverMillis = 500;
    long trace =
        underRoot(() -> {
          CompletableFuture<String> response = get();
          long deadline = System.nanoTime() + SECONDS.toNanos(5);
          while (inFlight.get() == null && System.nanoTime() < deadline) {
            inFlight.set(channel.attr(CALL_KEY).get());
          }
          return response;
        });
    loopBarrier();
    return trace;
  }

  @Test
  void aRequestGetsARemoteCallTaskForkedFromTheIssuer() throws Exception {
    AtomicReference<LogicalTask> inFlight = new AtomicReference<>();
    long trace = getUnderRoot(inFlight);

    LogicalTask call = inFlight.get();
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
    AtomicReference<LogicalTask> first = new AtomicReference<>();
    getUnderRoot(first);
    AtomicReference<LogicalTask> second = new AtomicReference<>();
    getUnderRoot(second);

    assertNotNull(first.get());
    assertNotNull(second.get());
    assertNotSame(first.get(), second.get(), "the second request replaced the call of the first");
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
    AtomicReference<LogicalTask> inFlight = new AtomicReference<>();
    long trace = getUnderRoot(inFlight);
    LogicalTask call = inFlight.get();
    assertNotNull(call, "the sampled request set the slot");
    // a call whose response did not end (an abandoned request) is still in the slot
    channel.attr(CALL_KEY).set(call);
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
    AtomicReference<LogicalTask> inFlight = new AtomicReference<>();
    long trace = getUnderRoot(inFlight);
    LogicalTask call = inFlight.get();
    assertNotNull(call, "the first request set the slot");
    // a call whose response did not end (an abandoned request) is still in the slot
    channel.attr(CALL_KEY).set(call);
    int segmentsBefore = sink.segmentsOf(trace, call.id()).size();

    underRoot(() -> getWithHeader("amz-sdk-invocation-id", "invocation"));
    loopBarrier();

    assertNull(channel.attr(CALL_KEY).get(), "the AWS request left the call of the one before");
    assertEquals(
        segmentsBefore,
        sink.segmentsOf(trace, call.id()).size(),
        "the stale call runs nothing: " + sink.describe(trace));
  }

  /** A request that counts the reads a call type is built from. */
  static final class CountingRequest extends DefaultHttpRequest {
    int reads;

    CountingRequest() {
      super(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    }

    @Override
    public HttpMethod method() {
      reads++;
      return super.method();
    }

    @Override
    public HttpHeaders headers() {
      reads++;
      return super.headers();
    }
  }

  @Test
  void anUnsampledRequestBuildsNoCallWhileASampledTraceIsLive() throws Exception {
    LogicalTasks sampling = (LogicalTasks) engine;
    LogicalTasks unsampled = new LogicalTasks(sink, 0.0, 5000, SECONDS.toNanos(60));
    LogicalTasks.install(unsampled);
    AgentSpan unsampledSpan = startSpan("test", "unsampled.op");
    LogicalTasks.install(sampling);
    CountingRequest request = new CountingRequest();
    request.headers().set("Host", host());
    AgentSpan sampledRoot = startSpan("test", "sampled.op");
    try (ContextScope ignored = activateSpan(sampledRoot)) {
      assertTrue(LogicalTasks.hasLiveTraces(), "a sampled trace is live");

      request.reads = 0;
      NettyHttpClientDecorator.forkRemoteCall(
          channel, Context.current().with(unsampledSpan), request);
      assertEquals(0, request.reads, "the type of an unsampled request was built");
      assertNull(channel.attr(CALL_KEY).get(), "an unsampled request has no call");

      NettyHttpClientDecorator.forkRemoteCall(
          channel, Context.current().with(sampledRoot), request);
      assertTrue(request.reads > 0, "the type of a sampled request is built");
      assertNotNull(channel.attr(CALL_KEY).get(), "a sampled request has its call");
    } finally {
      unsampledSpan.finish();
      sampledRoot.finish();
    }
  }
}
