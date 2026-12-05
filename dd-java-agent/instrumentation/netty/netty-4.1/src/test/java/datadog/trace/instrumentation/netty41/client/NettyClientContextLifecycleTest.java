package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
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
import org.tabletest.junit.TableTest;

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
  void untrackedCallbackDoesNotHideConnectionCreationContext() {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan parent = startSpan("test", "connection-parent");
    EmbeddedChannel destination = new EmbeddedChannel(new HttpClientTracingHandler());
    destination
        .attr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY)
        .set(Context.root().with(parent).with(requestKey, "connection").capture());
    EmbeddedChannel untracked =
        new EmbeddedChannel(
            new HttpClientTracingHandler(),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                assertSame(noopSpan(), Context.current());
                writeRequest(destination);
                ctx.fireChannelRead(msg);
              }
            });
    try {
      completeResponse(untracked);
      assertSame(parent, destination.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
      assertEquals("connection", destination.attr(CONTEXT_ATTRIBUTE_KEY).get().get(requestKey));
    } finally {
      completeResponse(destination);
      untracked.finishAndReleaseAll();
      destination.finishAndReleaseAll();
      parent.finish();
    }
  }

  @Test
  void noopSpanWithCallerDataStillTakesPrecedenceOverConnectionContext() {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan parent = startSpan("test", "connection-parent");
    EmbeddedChannel channel = new EmbeddedChannel(new HttpClientTracingHandler());
    channel.attr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY).set(parent.capture());
    try {
      try (ContextScope ignored =
          Context.root().with(noopSpan()).with(requestKey, "caller").attach()) {
        writeRequest(channel);
        assertSame(noopSpan(), channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
        assertEquals("caller", channel.attr(CONTEXT_ATTRIBUTE_KEY).get().get(requestKey));
      }
    } finally {
      completeResponse(channel);
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  @TableTest({
    "Scenario                | Fail  | Headers received",
    "error before headers    | true  | false           ",
    "inactive before headers | false | false           ",
    "error after headers     | true  | true            ",
    "inactive after headers  | false | true            "
  })
  void terminalCallbacksPreserveContextAndClearExchange(boolean fail, boolean headersReceived) {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan parent = startSpan("test", "request-parent");
    AtomicReference<String> seenValue = new AtomicReference<>();
    AtomicReference<AgentSpan> seenSpan = new AtomicReference<>();
    AtomicReference<String> seenEvent = new AtomicReference<>();
    EmbeddedChannel channel =
        new EmbeddedChannel(
            new HttpClientTracingHandler(),
            new ChannelInboundHandlerAdapter() {
              private void record(String event) {
                seenValue.set(Context.current().get(requestKey));
                seenSpan.set(AgentSpan.current());
                seenEvent.set(event);
              }

              @Override
              public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                record("error");
              }

              @Override
              public void channelInactive(ChannelHandlerContext ctx) {
                record("inactive");
                ctx.fireChannelInactive();
              }
            });
    try {
      try (ContextScope ignored =
          Context.root().with(parent).with(requestKey, "request").attach()) {
        writeRequest(channel);
      }
      if (headersReceived) {
        deliver(channel, new DefaultHttpResponse(HTTP_1_1, OK));
      }
      if (fail) {
        channel.pipeline().fireExceptionCaught(new IllegalStateException("request failed"));
      } else {
        channel.close();
        channel.runPendingTasks();
      }
      assertEquals(fail ? "error" : "inactive", seenEvent.get());
      assertEquals("request", seenValue.get());
      assertSame(parent, seenSpan.get());
      assertEquals(0, parent.getDurationNano());
      assertNull(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
    } finally {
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
      deliver(channel, new DefaultHttpResponse(HTTP_1_1, OK));
      assertSame(parent, AgentSpan.fromContext(channel.attr(CONTEXT_ATTRIBUTE_KEY).get()));
      deliver(channel, LastHttpContent.EMPTY_LAST_CONTENT);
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
      deliver(channel, new DefaultFullHttpResponse(HTTP_1_1, CONTINUE));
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
      deliver(channel, upgrade);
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
      deliver(channel, upgrade);
      deliver(channel, LastHttpContent.EMPTY_LAST_CONTENT);
      assertSame(parent, AgentSpan.fromContext(channel.attr(CONTEXT_ATTRIBUTE_KEY).get()));
    } finally {
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  @Test
  void httpResponsesAfterH2cUpgradeCanStillCompleteTheExchange() {
    AgentSpan parent = startSpan("test", "request-parent");
    EmbeddedChannel channel = new EmbeddedChannel(new HttpClientTracingHandler());
    try {
      try (ContextScope ignored = Context.root().with(parent).attach()) {
        writeRequest(channel);
      }
      Context original = channel.attr(CONTEXT_ATTRIBUTE_KEY).get();
      DefaultFullHttpResponse upgrade = new DefaultFullHttpResponse(HTTP_1_1, SWITCHING_PROTOCOLS);
      upgrade.headers().set("upgrade", "h2c");
      deliver(channel, upgrade);
      assertSame(original, channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      completeResponse(channel);
      assertNull(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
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
    deliver(channel, new DefaultFullHttpResponse(HTTP_1_1, OK));
  }

  private static void deliver(EmbeddedChannel channel, Object message) {
    channel.writeInbound(message);
    ReferenceCountUtil.release(channel.readInbound());
  }
}
