package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CLIENT_PARENT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONTEXT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.HTTP_CLIENT_UPGRADED_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.REQUEST_HANDOFF_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.Http2MultiplexHandlerStreamChannelInstrumentation.PropagateContextAdvice.afterCreate;
import static io.netty.buffer.Unpooled.EMPTY_BUFFER;
import static io.netty.handler.codec.http.HttpResponseStatus.OK;
import static io.netty.handler.codec.http.HttpResponseStatus.SWITCHING_PROTOCOLS;
import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;
import static io.netty.util.AttributeKey.valueOf;
import static io.netty.util.ReferenceCountUtil.release;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.instrumentation.netty41.NettyChannelPipelineInstrumentation.ConnectAdvice;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketHandshakeException;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import java.net.URI;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

class NettyClientContextLifecycleTest extends AbstractInstrumentationTest {

  @TableTest({
    "Scenario                | Signal   | With parent",
    "response with parent    | response | true       ",
    "response without parent | response | false      ",
    "error with parent       | error    | true       ",
    "error without parent    | error    | false      ",
    "close with parent       | close    | true       ",
    "close without parent    | close    | false      "
  })
  void h2cHandoffTransfersParentContextAndClearsItOnStreamCompletion(
      String signal, boolean withParent) {
    ContextKey<String> requestKey = ContextKey.named("netty-h2c-request");
    Baggage baggage = Baggage.create(singletonMap("user.id", "caller"));
    AgentSpan parent = withParent ? startSpan("test", "request-parent") : null;
    Context caller = Context.root().with(baggage).with(requestKey, "request");
    if (withParent) {
      caller = caller.with(parent);
    }
    AtomicReference<Context> received = new AtomicReference<>();
    EmbeddedChannel connection = new EmbeddedChannel(new HttpClientTracingHandler());
    EmbeddedChannel stream =
        new EmbeddedChannel(
            new HttpClientTracingHandler(),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object message) {
                received.set(Context.current());
                ctx.fireChannelRead(message);
              }

              @Override
              public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                received.set(Context.current());
              }

              @Override
              public void channelInactive(ChannelHandlerContext ctx) {
                received.set(Context.current());
              }
            }) {
          @Override
          public Channel parent() {
            return connection;
          }
        };
    try {
      try (ContextScope ignored = caller.attach()) {
        writeRequest(connection);
      }
      Context request = connection.attr(CONTEXT_ATTRIBUTE_KEY).get();
      AgentSpan client = AgentSpan.fromContext(request);

      // The upgrade stream takes over the initial HTTP/1.1 exchange.
      // EmbeddedChannel has already fired registration events; the real handoff runs at
      // construction.
      stream.attr(CONTEXT_ATTRIBUTE_KEY).remove();
      afterCreate(stream);

      assertNull(connection.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(connection.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
      assertSame(request, stream.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertSame(caller, stream.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
      switch (signal) {
        case "response":
          deliver(stream, new DefaultHttpResponse(HTTP_1_1, OK));
          assertSame(baggage, Baggage.fromContext(received.get()));
          assertSame(withParent ? parent : noopSpan(), AgentSpan.fromContext(received.get()));
          deliver(stream, LastHttpContent.EMPTY_LAST_CONTENT);
          break;
        case "error":
          stream.pipeline().fireExceptionCaught(new IllegalStateException("request failed"));
          break;
        case "close":
          stream.close();
          stream.runPendingTasks();
          break;
        default:
          throw new AssertionError(signal);
      }
      assertSame(baggage, Baggage.fromContext(received.get()));
      assertEquals("request", received.get().get(requestKey));
      assertSame(withParent ? parent : noopSpan(), AgentSpan.fromContext(received.get()));
      if (withParent) {
        assertSame(caller, received.get());
        assertEquals(0, parent.getDurationNano());
      }
      assertTrue(client.getDurationNano() > 0);
      assertEquals("error".equals(signal), client.isError());
      assertNull(stream.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(stream.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
      assertTrue(connection.isOpen());
      assertNull(connection.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(connection.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
    } finally {
      stream.finishAndReleaseAll();
      connection.finishAndReleaseAll();
      if (parent != null) {
        parent.finish();
      }
    }
  }

  @Test
  void fireEventsPreserveLiveContextAndRestoreCaller() {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan parent = startSpan("test", "request-parent");
    AtomicReference<Context> seen = new AtomicReference<>();
    EmbeddedChannel channel =
        new EmbeddedChannel(
            new HttpClientTracingHandler(),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
                seen.set(Context.current());
              }
            });
    Context original = Context.root().with(parent).with(requestKey, "original");
    try {
      try (ContextScope ignored = original.attach()) {
        writeRequest(channel);
        AgentSpan client = AgentSpan.fromContext(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
        channel.pipeline().fireUserEventTriggered(new Object());
        assertSame(client, AgentSpan.fromContext(seen.get()));
        assertEquals("original", seen.get().get(requestKey));
        assertSame(original, Context.current());
        Context updated = original.with(requestKey, "updated");
        try (ContextScope changed = updated.attach()) {
          channel.pipeline().fireUserEventTriggered(new Object());
          assertSame(client, AgentSpan.fromContext(seen.get()));
          assertEquals("updated", seen.get().get(requestKey));
          assertSame(updated, Context.current());
        }
      }
    } finally {
      completeResponse(channel);
      channel.finishAndReleaseAll();
      parent.finish();
    }
    assertNull(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
  }

  @TableTest({
    "scenario                     | staleHandoff",
    "fresh connection context     | false       ",
    "stale request handoff marker | true        "
  })
  void callerContextTakesPrecedenceOverConnectionCreationContext(boolean staleHandoff) {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan poolParent = startSpan("test", "pool-parent");
    AgentSpan requestParent = startSpan("test", "request-parent");
    EmbeddedChannel channel = new EmbeddedChannel(new HttpClientTracingHandler());
    try {
      if (staleHandoff) {
        channel.attr(REQUEST_HANDOFF_ATTRIBUTE_KEY).set(Boolean.TRUE);
      }
      try (ContextScope ignored =
          Context.root().with(poolParent).with(requestKey, "pool").attach()) {
        ConnectAdvice.addParentSpan(channel.pipeline());
      }
      try (ContextScope ignored =
          Context.root().with(requestParent).with(requestKey, "request").attach()) {
        writeRequest(channel);
        assertSame(
            requestParent, AgentSpan.fromContext(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get()));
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
        assertNull(AgentSpan.fromContext(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get()));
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
      assertSame(parent, AgentSpan.fromContext(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get()));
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
      assertNull(untracked.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
      assertSame(
          parent, AgentSpan.fromContext(destination.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get()));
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
        assertSame(
            noopSpan(), AgentSpan.fromContext(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get()));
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

  @TableTest({
    "Scenario | Fail ",
    "response | false",
    "error    | true "
  })
  void httpRequestAfterRejectedWebsocketHandshakeClearsExchange(boolean fail) {
    AgentSpan handshakeParent = startSpan("test", "handshake-parent");
    AgentSpan httpParent = startSpan("test", "http-parent");
    AtomicReference<Throwable> failure = new AtomicReference<>();
    WebSocketClientHandshaker handshaker =
        WebSocketClientHandshakerFactory.newHandshaker(
            URI.create("ws://localhost/"),
            WebSocketVersion.V13,
            null,
            false,
            new DefaultHttpHeaders());
    EmbeddedChannel channel =
        new EmbeddedChannel(
            new HttpClientTracingHandler(),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                if (msg instanceof FullHttpResponse
                    && SWITCHING_PROTOCOLS.equals(((FullHttpResponse) msg).status())) {
                  try {
                    handshaker.finishHandshake(ctx.channel(), (FullHttpResponse) msg);
                  } finally {
                    release(msg);
                  }
                } else {
                  ctx.fireChannelRead(msg);
                }
              }

              @Override
              public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                failure.set(cause);
              }
            });
    try {
      try (ContextScope ignored = handshakeParent.attach()) {
        writeRequest(channel);
      }
      DefaultFullHttpResponse upgrade = new DefaultFullHttpResponse(HTTP_1_1, SWITCHING_PROTOCOLS);
      upgrade.headers().set("upgrade", "websocket");
      upgrade.headers().set("connection", "upgrade");
      upgrade.headers().set("sec-websocket-accept", "invalid");
      deliver(channel, upgrade);
      assertInstanceOf(WebSocketHandshakeException.class, failure.get());
      assertFalse(handshaker.isHandshakeComplete());
      assertTrue(channel.isOpen());
      try (ContextScope ignored = httpParent.attach()) {
        writeRequest(channel);
      }
      assertSame(
          httpParent, AgentSpan.fromContext(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get()));
      if (fail) {
        channel.pipeline().fireExceptionCaught(new IllegalStateException("request failed"));
      } else {
        completeResponse(channel);
      }
      assertNull(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
      assertFalse(channel.hasAttr(HTTP_CLIENT_UPGRADED_ATTRIBUTE_KEY));
    } finally {
      channel.finishAndReleaseAll();
      httpParent.finish();
      handshakeParent.finish();
    }
  }

  @Test
  void connectRetainsContextUntilTheTunneledRequest() {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan parent = startSpan("test", "request-parent");
    EmbeddedChannel channel =
        new EmbeddedChannel(
            new HttpClientTracingHandler(),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
                // TLS handshake completion starts the tunneled request after CONNECT delivery.
                writeRequest((EmbeddedChannel) ctx.channel());
              }
            });
    try {
      try (ContextScope ignored =
          Context.root().with(parent).with(requestKey, "request").attach()) {
        writeRequest(channel, HttpMethod.CONNECT);
      }
      AgentSpan connect = AgentSpan.fromContext(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      completeResponse(channel);
      assertTrue(connect.getDurationNano() > 0);
      channel.pipeline().fireUserEventTriggered(new Object());
      assertFalse(channel.hasAttr(valueOf("datadog.server.request.contexts")));
      assertSame(parent, AgentSpan.fromContext(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get()));
      assertEquals("request", channel.attr(CONTEXT_ATTRIBUTE_KEY).get().get(requestKey));
      assertFalse(channel.hasAttr(HTTP_CLIENT_UPGRADED_ATTRIBUTE_KEY));
      completeResponse(channel);
      assertNull(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
    } finally {
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  @Test
  void rejectedConnectClearsExchangeContext() {
    AgentSpan parent = startSpan("test", "request-parent");
    EmbeddedChannel channel = new EmbeddedChannel(new HttpClientTracingHandler());
    try {
      try (ContextScope ignored = parent.attach()) {
        writeRequest(channel, HttpMethod.CONNECT);
      }
      AgentSpan connect = AgentSpan.fromContext(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      deliver(
          channel,
          new DefaultFullHttpResponse(HTTP_1_1, HttpResponseStatus.PROXY_AUTHENTICATION_REQUIRED));
      assertTrue(connect.getDurationNano() > 0);
      assertNull(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
      assertFalse(channel.hasAttr(HTTP_CLIENT_UPGRADED_ATTRIBUTE_KEY));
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

  @TableTest({
    "Scenario    | Status",
    "final       | 200   ",
    "continue    | 100   ",
    "early hints | 103   "
  })
  void forwardingResponsePreservesHandlerBaggage(int status) {
    AgentSpan parent = startSpan("test", "request-parent");
    Baggage handlerBaggage = Baggage.create(singletonMap("handler", "handler-value"));
    AtomicReference<AgentSpan> handlerSpan = new AtomicReference<>();
    AtomicReference<Context> downstream = new AtomicReference<>();
    EmbeddedChannel channel =
        new EmbeddedChannel(
            new HttpClientTracingHandler(),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                AgentSpan child = startSpan("test", "handler-child");
                handlerSpan.set(child);
                try (ContextScope ignored =
                    Context.current().with(handlerBaggage).with(child).attach()) {
                  ctx.fireChannelRead(msg);
                  assertSame(child, AgentSpan.current());
                } finally {
                  child.finish();
                }
              }
            },
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                downstream.set(Context.current());
                ctx.fireChannelRead(msg);
              }
            });
    try {
      try (ContextScope ignored = parent.attach()) {
        writeRequest(channel);
      }
      deliver(channel, new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.valueOf(status)));
      assertSame(
          status < 200 ? handlerSpan.get() : parent, AgentSpan.fromContext(downstream.get()));
      assertSame(handlerBaggage, Baggage.fromContext(downstream.get()));
      if (status < 200) {
        completeResponse(channel);
      } else {
        deliver(channel, new DefaultHttpContent(EMPTY_BUFFER));
        assertSame(parent, AgentSpan.fromContext(downstream.get()));
        assertSame(handlerBaggage, Baggage.fromContext(downstream.get()));
        deliver(channel, LastHttpContent.EMPTY_LAST_CONTENT);
      }
      assertNull(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
    } finally {
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  @TableTest({
    "Scenario      | Status",
    "continue      | 100   ",
    "early hints   | 103   ",
    "other upgrade | 101   "
  })
  void informationalResponseRestoresParentWithoutCompletingTheExchange(int status) {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan parent = startSpan("test", "request-parent");
    AtomicReference<AgentSpan> seenSpan = new AtomicReference<>();
    AtomicReference<String> seenValue = new AtomicReference<>();
    EmbeddedChannel channel =
        new EmbeddedChannel(
            new HttpClientTracingHandler(),
            new ChannelInboundHandlerAdapter(),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                seenSpan.set(AgentSpan.current());
                seenValue.set(Context.current().get(requestKey));
                ctx.fireChannelRead(msg);
              }
            });
    try {
      try (ContextScope ignored =
          Context.root().with(parent).with(requestKey, "request").attach()) {
        writeRequest(channel);
      }
      Context original = channel.attr(CONTEXT_ATTRIBUTE_KEY).get();
      AgentSpan client = AgentSpan.fromContext(original);
      deliver(channel, new DefaultFullHttpResponse(HTTP_1_1, HttpResponseStatus.valueOf(status)));
      assertSame(parent, seenSpan.get());
      assertEquals("request", seenValue.get());
      assertSame(original, channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertEquals(0, client.getDurationNano());
      completeResponse(channel);
      assertTrue(client.getDurationNano() > 0);
      assertNull(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
    } finally {
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  @Test
  void nestedInformationalCallbacksRestoreTheOuterCallbackGuard() {
    AgentSpan outerParent = startSpan("test", "outer-parent");
    AgentSpan innerParent = startSpan("test", "inner-parent");
    AtomicReference<AgentSpan> forwarded = new AtomicReference<>();
    AtomicReference<AgentSpan> afterDelivery = new AtomicReference<>();
    EmbeddedChannel inner = new EmbeddedChannel(new HttpClientTracingHandler());
    EmbeddedChannel outer =
        new EmbeddedChannel(
            new HttpClientTracingHandler(),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                if (((HttpResponse) msg).status().code() < 200) {
                  deliver(
                      inner, new DefaultFullHttpResponse(HTTP_1_1, HttpResponseStatus.CONTINUE));
                }
                ctx.fireChannelRead(msg);
              }
            },
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                forwarded.set(AgentSpan.current());
                ctx.fireChannelRead(msg);
              }

              @Override
              public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
                afterDelivery.set(AgentSpan.current());
              }
            });
    try {
      try (ContextScope ignored = innerParent.attach()) {
        writeRequest(inner);
      }
      try (ContextScope ignored = outerParent.attach()) {
        writeRequest(outer);
      }
      AgentSpan client = AgentSpan.fromContext(outer.attr(CONTEXT_ATTRIBUTE_KEY).get());
      deliver(outer, new DefaultFullHttpResponse(HTTP_1_1, HttpResponseStatus.CONTINUE));
      assertSame(outerParent, forwarded.get());
      outer.pipeline().fireUserEventTriggered(new Object());
      assertSame(client, afterDelivery.get());
      completeResponse(inner);
      completeResponse(outer);
    } finally {
      outer.finishAndReleaseAll();
      inner.finishAndReleaseAll();
      outerParent.finish();
      innerParent.finish();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"websocket", "WebSocket"})
  void websocketUpgradeRetainsItsParentContext(String protocol) {
    AgentSpan parent = startSpan("test", "request-parent");
    EmbeddedChannel channel = new EmbeddedChannel(new HttpClientTracingHandler());
    try {
      try (ContextScope ignored = Context.root().with(parent).attach()) {
        writeRequest(channel);
      }
      DefaultFullHttpResponse upgrade = new DefaultFullHttpResponse(HTTP_1_1, SWITCHING_PROTOCOLS);
      upgrade.headers().set("upgrade", protocol);
      deliver(channel, upgrade);
      assertSame(parent, AgentSpan.fromContext(channel.attr(CONTEXT_ATTRIBUTE_KEY).get()));
    } finally {
      channel.finishAndReleaseAll();
      parent.finish();
    }
  }

  @Test
  void websocketExceptionRetainsContextForLaterFrames() {
    ContextKey<String> requestKey = ContextKey.named("netty-test-request");
    AgentSpan parent = startSpan("test", "request-parent");
    AtomicReference<String> seenValue = new AtomicReference<>();
    AtomicReference<AgentSpan> seenSpan = new AtomicReference<>();
    EmbeddedChannel channel =
        new EmbeddedChannel(
            new ChannelInboundHandlerAdapter() {
              private boolean firstFrame = true;

              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                if (msg instanceof TextWebSocketFrame && firstFrame) {
                  firstFrame = false;
                  release(msg);
                  throw new DecoderException("recoverable frame error");
                }
                ctx.fireChannelRead(msg);
              }
            },
            new HttpClientTracingHandler(),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                if (msg instanceof TextWebSocketFrame) {
                  seenValue.set(Context.current().get(requestKey));
                  seenSpan.set(AgentSpan.current());
                }
                ctx.fireChannelRead(msg);
              }

              @Override
              public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                assertSame(parent, AgentSpan.current());
              }
            });
    try {
      try (ContextScope ignored =
          Context.root().with(parent).with(requestKey, "request").attach()) {
        writeRequest(channel);
      }
      DefaultFullHttpResponse upgrade = new DefaultFullHttpResponse(HTTP_1_1, SWITCHING_PROTOCOLS);
      upgrade.headers().set("upgrade", "websocket");
      deliver(channel, upgrade);
      deliver(channel, new TextWebSocketFrame("invalid"));
      deliver(channel, new TextWebSocketFrame("valid"));
      assertEquals("request", seenValue.get());
      assertSame(parent, seenSpan.get());
      assertEquals(0, parent.getDurationNano());
      channel.close();
      channel.runPendingTasks();
      assertNull(channel.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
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

  private static void writeRequest(EmbeddedChannel channel) {
    writeRequest(channel, HttpMethod.GET);
  }

  private static void writeRequest(EmbeddedChannel channel, HttpMethod method) {
    channel.writeOutbound(new DefaultFullHttpRequest(HTTP_1_1, method, "/"));
    release(channel.readOutbound());
  }

  private static void completeResponse(EmbeddedChannel channel) {
    deliver(channel, new DefaultFullHttpResponse(HTTP_1_1, OK));
  }

  private static void deliver(EmbeddedChannel channel, Object message) {
    channel.writeInbound(message);
    release(channel.readInbound());
  }
}
