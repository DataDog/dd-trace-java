package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CLIENT_PARENT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONTEXT_ATTRIBUTE_KEY;
import static io.netty.handler.codec.http.HttpResponseStatus.CONTINUE;
import static io.netty.handler.codec.http.HttpResponseStatus.OK;
import static io.netty.handler.codec.http.HttpResponseStatus.SWITCHING_PROTOCOLS;
import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class NettyClientContextLifecycleTest extends AbstractInstrumentationTest {

  @Test
  void callerContextTakesPrecedenceOverConnectionCreationContext() {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan poolParent = startSpan("test", "pool-parent");
    AgentSpan requestParent = startSpan("test", "request-parent");
    EmbeddedChannel channel = new EmbeddedChannel(new HttpClientTracingHandler());
    channel
        .attr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY)
        .set(Context.root().with(poolParent).with(requestKey, "pool").capture());
    try {
      try (ContextScope ignored =
          Context.root().with(requestParent).with(requestKey, "request").attach()) {
        writeRequest(channel);
        assertSame(requestParent, channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
        assertEquals("request", channel.attr(CONTEXT_ATTRIBUTE_KEY).get().get(requestKey));
        assertNull(channel.attr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY).get());
      }
    } finally {
      completeResponse(channel);
      channel.finishAndReleaseAll();
      requestParent.finish();
      poolParent.finish();
    }
  }

  @Test
  void callerContextWithoutASpanStillTakesPrecedenceOverConnectionContext() {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan poolParent = startSpan("test", "pool-parent");
    EmbeddedChannel channel = new EmbeddedChannel(new HttpClientTracingHandler());
    channel
        .attr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY)
        .set(Context.root().with(poolParent).capture());
    try {
      try (ContextScope ignored = Context.root().with(requestKey, "request").attach()) {
        writeRequest(channel);
        assertNull(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
        assertEquals("request", channel.attr(CONTEXT_ATTRIBUTE_KEY).get().get(requestKey));
      }
    } finally {
      completeResponse(channel);
      channel.finishAndReleaseAll();
      poolParent.finish();
    }
  }

  @Test
  void connectionCreationContextRemainsTheFallbackWithoutCallerContext() {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan parent = startSpan("test", "connection-parent");
    EmbeddedChannel channel = new EmbeddedChannel(new HttpClientTracingHandler());
    channel
        .attr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY)
        .set(Context.root().with(parent).with(requestKey, "connection").capture());
    try {
      writeRequest(channel);
      assertSame(parent, channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
      assertEquals("connection", channel.attr(CONTEXT_ATTRIBUTE_KEY).get().get(requestKey));
      assertNull(channel.attr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY).get());
    } finally {
      completeResponse(channel);
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  @Test
  void contextIsRetainedThroughResponseBodyAndClearedAtItsEnd() {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan parent = startSpan("test", "request-parent");
    EmbeddedChannel channel = new EmbeddedChannel(new HttpClientTracingHandler());
    try {
      try (ContextScope ignored =
          Context.root().with(parent).with(requestKey, "request").attach()) {
        writeRequest(channel);
      }
      channel.writeInbound(new DefaultHttpResponse(HTTP_1_1, OK));
      assertSame(parent, AgentSpan.fromContext(channel.attr(CONTEXT_ATTRIBUTE_KEY).get()));
      ReferenceCountUtil.release(channel.readInbound());
      channel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
      ReferenceCountUtil.release(channel.readInbound());
      assertNull(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
    } finally {
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  @Test
  void responseCallbacksRestoreTheFullRequestContext() {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan parent = startSpan("test", "request-parent");
    AtomicReference<String> seen = new AtomicReference<>();
    EmbeddedChannel channel =
        new EmbeddedChannel(
            new HttpClientTracingHandler(),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                seen.set(Context.current().get(requestKey));
                ctx.fireChannelRead(msg);
              }
            });
    try {
      try (ContextScope ignored =
          Context.root().with(parent).with(requestKey, "request").attach()) {
        writeRequest(channel);
      }
      completeResponse(channel);
      assertEquals("request", seen.get());
    } finally {
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  @Test
  void completingAResponseDoesNotClearARequestStartedByItsCallback() {
    AgentSpan parent = startSpan("test", "request-parent");
    AtomicReference<Context> next = new AtomicReference<>();
    EmbeddedChannel channel =
        new EmbeddedChannel(
            new HttpClientTracingHandler(),
            new ChannelInboundHandlerAdapter() {
              private boolean first = true;

              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                if (first) {
                  first = false;
                  writeRequest((EmbeddedChannel) ctx.channel());
                  next.set(ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY).get());
                }
                ctx.fireChannelRead(msg);
              }
            });
    try {
      try (ContextScope ignored = Context.root().with(parent).attach()) {
        writeRequest(channel);
      }
      completeResponse(channel);
      assertSame(next.get(), channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      completeResponse(channel);
    } finally {
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  @Test
  void informationalResponseDoesNotCompleteTheExchange() {
    AgentSpan parent = startSpan("test", "request-parent");
    EmbeddedChannel channel = new EmbeddedChannel(new HttpClientTracingHandler());
    try {
      try (ContextScope ignored = Context.root().with(parent).attach()) {
        writeRequest(channel);
      }
      Context original = channel.attr(CONTEXT_ATTRIBUTE_KEY).get();
      channel.writeInbound(new DefaultFullHttpResponse(HTTP_1_1, CONTINUE));
      ReferenceCountUtil.release(channel.readInbound());
      assertSame(original, channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      completeResponse(channel);
      assertNull(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
    } finally {
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  @Test
  void websocketUpgradeRetainsItsParentContext() {
    AgentSpan parent = startSpan("test", "request-parent");
    EmbeddedChannel channel = new EmbeddedChannel(new HttpClientTracingHandler());
    try {
      try (ContextScope ignored = Context.root().with(parent).attach()) {
        writeRequest(channel);
      }
      DefaultFullHttpResponse upgrade = new DefaultFullHttpResponse(HTTP_1_1, SWITCHING_PROTOCOLS);
      upgrade.headers().set("upgrade", "websocket");
      channel.writeInbound(upgrade);
      ReferenceCountUtil.release(channel.readInbound());
      assertSame(parent, AgentSpan.fromContext(channel.attr(CONTEXT_ATTRIBUTE_KEY).get()));
    } finally {
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  @Test
  void streamedWebsocketUpgradeRetainsItsParentContext() {
    AgentSpan parent = startSpan("test", "request-parent");
    EmbeddedChannel channel = new EmbeddedChannel(new HttpClientTracingHandler());
    try {
      try (ContextScope ignored = Context.root().with(parent).attach()) {
        writeRequest(channel);
      }
      DefaultHttpResponse upgrade = new DefaultHttpResponse(HTTP_1_1, SWITCHING_PROTOCOLS);
      upgrade.headers().set("upgrade", "websocket");
      channel.writeInbound(upgrade);
      ReferenceCountUtil.release(channel.readInbound());
      channel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
      ReferenceCountUtil.release(channel.readInbound());
      assertSame(parent, AgentSpan.fromContext(channel.attr(CONTEXT_ATTRIBUTE_KEY).get()));
    } finally {
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  private static void writeRequest(EmbeddedChannel channel) {
    channel.writeOutbound(new DefaultFullHttpRequest(HTTP_1_1, HttpMethod.GET, "/"));
    ReferenceCountUtil.release(channel.readOutbound());
  }

  private static void completeResponse(EmbeddedChannel channel) {
    channel.writeInbound(new DefaultFullHttpResponse(HTTP_1_1, OK));
    ReferenceCountUtil.release(channel.readInbound());
  }
}
