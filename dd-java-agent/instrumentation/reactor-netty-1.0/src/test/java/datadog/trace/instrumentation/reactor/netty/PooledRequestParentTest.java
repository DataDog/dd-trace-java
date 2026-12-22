package datadog.trace.instrumentation.reactor.netty;

import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE_INJECT;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONTEXT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.REQUEST_HANDOFF_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.reactor.netty.CaptureConnectSpan.CONNECT_CONTEXT;
import static io.netty.handler.codec.http.HttpMethod.GET;
import static io.netty.handler.codec.http.HttpResponseStatus.OK;
import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;
import static io.netty.util.ReferenceCountUtil.release;
import static java.lang.Long.toUnsignedString;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.DDSpan;
import datadog.trace.instrumentation.netty41.client.HttpClientTracingHandler;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import org.tabletest.junit.TableTest;
import reactor.netty.Connection;
import reactor.netty.http.client.HttpClientRequest;

@WithConfig(key = TRACE_PROPAGATION_STYLE_INJECT, value = "datadog")
class PooledRequestParentTest extends AbstractInstrumentationTest {
  @TableTest({
    "scenario                      | reuseChannel",
    "handoff to another connection | false       ",
    "reuse previous connection     | true        "
  })
  @SuppressWarnings("unchecked")
  void nextRequestUsesItsOwnParentDuringPreviousResponse(boolean reuseChannel) {
    ContextKey<String> requestKey = ContextKey.named("pooled-request-test");
    AgentSpan previousParent = startSpan("test", "previous-webclient");
    AgentSpan nextParent = startSpan("test", "next-webclient");
    EmbeddedChannel previousChannel = new EmbeddedChannel(new HttpClientTracingHandler());
    EmbeddedChannel nextChannel =
        reuseChannel ? previousChannel : new EmbeddedChannel(new HttpClientTracingHandler());

    HttpClientRequest nextRequest = mock(HttpClientRequest.class);
    when(nextRequest.currentContextView())
        .thenReturn(
            reactor.util.context.Context.of(
                CONNECT_CONTEXT, Context.root().with(nextParent).with(requestKey, "next")));
    ContextStore<HttpClientRequest, Context> requestContexts = mock(ContextStore.class);
    TransferConnectSpan transfer = new TransferConnectSpan(requestContexts);

    previousChannel
        .pipeline()
        .addLast(
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object message) {
                assertSame(previousParent, AgentSpan.current());
                // Model the pool handing off another connection inline during response delivery.
                nextChannel
                    .attr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY)
                    .set(previousParent.capture());
                transfer.accept(nextRequest, Connection.from(nextChannel));
                nextChannel.writeOutbound(new DefaultFullHttpRequest(HTTP_1_1, GET, "/next"));
                assertSame(previousParent, AgentSpan.current());
                ctx.fireChannelRead(message);
              }
            });

    try {
      try (ContextScope ignored = previousParent.attach()) {
        previousChannel.writeOutbound(new DefaultFullHttpRequest(HTTP_1_1, GET, "/previous"));
      }
      previousChannel.writeInbound(new DefaultFullHttpResponse(HTTP_1_1, OK));

      if (reuseChannel) {
        release(previousChannel.readOutbound());
      }
      assertNull(nextChannel.attr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY).get());
      assertNull(nextChannel.attr(REQUEST_HANDOFF_ATTRIBUTE_KEY).get());
      assertEquals("next", nextChannel.attr(CONTEXT_ATTRIBUTE_KEY).get().get(requestKey));
      DDSpan nextNettySpan =
          (DDSpan) AgentSpan.fromContext(nextChannel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      DefaultFullHttpRequest wireRequest = nextChannel.readOutbound();
      try {
        long expectedParentId = nextParent.getSpanId();
        long actualParentId = nextNettySpan.getParentId();
        String expectedTraceId = nextParent.getTraceId().toHexString();
        String actualTraceId = nextNettySpan.getTraceId().toHexString();
        String expectedHeader = toUnsignedString(nextParent.getTraceId().toLong());
        String actualHeader = wireRequest.headers().get("x-datadog-trace-id");
        assertAll(
            () -> assertEquals(expectedParentId, actualParentId, "Netty parent ID"),
            () -> assertEquals(expectedTraceId, actualTraceId, "Netty trace ID"),
            () -> assertEquals(expectedHeader, actualHeader, "trace ID sent to the server"));
      } finally {
        release(wireRequest);
      }
    } finally {
      nextChannel.finishAndReleaseAll();
      if (!reuseChannel) {
        previousChannel.finishAndReleaseAll();
      }
      nextParent.finish();
      previousParent.finish();
    }
  }
}
