package datadog.trace.instrumentation.netty41.server;

import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE;
import static datadog.trace.api.gateway.Events.EVENTS;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONTEXT_ATTRIBUTE_KEY;
import static io.netty.buffer.Unpooled.copiedBuffer;
import static io.netty.handler.codec.http.HttpResponseStatus.OK;
import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;
import static io.netty.util.CharsetUtil.US_ASCII;
import static io.netty.util.ReferenceCountUtil.release;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import datadog.appsec.api.blocking.BlockingContentType;
import datadog.context.Context;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.api.gateway.SubscriptionService;
import datadog.trace.bootstrap.ActiveSubsystems;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.instrumentation.netty41.ServerRequestContext;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.ServerChannel;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2ServerUpgradeCodec;
import io.netty.handler.codec.http2.Http2StreamFrame;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.tabletest.junit.TableTest;

@WithConfig(key = TRACE_PROPAGATION_STYLE, value = "tracecontext,baggage")
class Http2ServerContextLifecycleTest extends AbstractInstrumentationTest {
  private static final int SOCKET_TIMEOUT_MILLIS = 10_000;
  private static final int SHUTDOWN_TIMEOUT_SECONDS = 5;

  @TableTest({
    "Scenario                | Block handshake | Expected status",
    "allowed frame response  | false           | 101            ",
    "blocked frame handshake | true            | 403            "
  })
  void frameStreamsApplyResponseBlockingBeforeUpgrade(boolean blockHandshake, int expectedStatus)
      throws Exception {
    AtomicReference<AgentSpan> original = new AtomicReference<>();
    AtomicReference<Context> delivered = new AtomicReference<>();
    CountDownLatch connectionClosed = new CountDownLatch(1);
    NioEventLoopGroup acceptor = new NioEventLoopGroup(1);
    NioEventLoopGroup worker = new NioEventLoopGroup(1);
    Channel server = null;
    AppSecCallbacks appSec = new AppSecCallbacks(blockHandshake ? "handshake-block" : "response");
    try {
      server =
          new ServerBootstrap()
              .group(acceptor, worker)
              .channel(NioServerSocketChannel.class)
              .childHandler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel connection) {
                      HttpServerCodec http1 = new HttpServerCodec();
                      Http2FrameCodec http2 = Http2FrameCodecBuilder.forServer().build();
                      Http2MultiplexHandler multiplexer =
                          new Http2MultiplexHandler(
                              new ChannelInitializer<Channel>() {
                                @Override
                                protected void initChannel(Channel stream) {
                                  stream
                                      .pipeline()
                                      .addLast(
                                          new SimpleChannelInboundHandler<Http2StreamFrame>() {
                                            @Override
                                            protected void channelRead0(
                                                ChannelHandlerContext ctx, Http2StreamFrame frame) {
                                              if (frame instanceof Http2HeadersFrame) {
                                                delivered.set(Context.current());
                                                ctx.write(
                                                    new DefaultHttp2HeadersFrame(
                                                        new DefaultHttp2Headers().status("200")));
                                                ctx.writeAndFlush(
                                                    new DefaultHttp2DataFrame(
                                                        copiedBuffer("hello", US_ASCII), true));
                                              }
                                            }
                                          });
                                }
                              });
                      connection
                          .pipeline()
                          .addLast(
                              http1,
                              new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelRead(ChannelHandlerContext ctx, Object message) {
                                  if (message instanceof HttpRequest) {
                                    original.set(AgentSpan.current());
                                  }
                                  ctx.fireChannelRead(message);
                                }

                                @Override
                                public void channelInactive(ChannelHandlerContext ctx) {
                                  ctx.fireChannelInactive();
                                  // Run after upstream tracing handlers finish their
                                  // channelInactive cleanup.
                                  ctx.executor().execute(connectionClosed::countDown);
                                }
                              },
                              new HttpServerUpgradeHandler(
                                  http1,
                                  protocol ->
                                      "h2c".contentEquals(protocol)
                                          ? new Http2ServerUpgradeCodec(http2, multiplexer)
                                          : null));
                    }
                  })
              .bind(new InetSocketAddress("127.0.0.1", 0))
              .sync()
              .channel();
      int responseStatus;
      try (Socket client = new Socket()) {
        client.connect(server.localAddress(), SOCKET_TIMEOUT_MILLIS);
        client.setSoTimeout(SOCKET_TIMEOUT_MILLIS);
        OutputStream output = client.getOutputStream();
        DataInputStream input = new DataInputStream(client.getInputStream());
        output.write(
            ("GET /frame-upgrade HTTP/1.1\r\nHost: localhost\r\n"
                    + "Connection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\n"
                    + "HTTP2-Settings: AAMAAABkAAQAAP__\r\nBaggage: user.id=caller\r\n\r\n")
                .getBytes(US_ASCII));
        output.flush();
        responseStatus = Integer.parseInt(readHttp1Headers(input).split(" ", 3)[1]);

        if (responseStatus == 101) {
          // Complete an accepted upgrade even when the policy should have blocked it, so the
          // regression proves that the application response reaches the client uninspected.
          output.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(US_ASCII));
          // Empty SETTINGS frame (RFC 9113 §6.5):
          // https://www.rfc-editor.org/rfc/rfc9113#section-6.5
          output.write(new byte[] {0, 0, 0, 4, 0, 0, 0, 0, 0});
          output.flush();
          assertEquals("hello", readHttp2Body(input, output));
        }
      }

      assertTrue(
          connectionClosed.await(SOCKET_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS),
          "server connection must close");
      AgentSpan serverSpan = original.get();
      assertNotNull(serverSpan);
      assertTrue(serverSpan.getDurationNano() > 0, "connection close must finish the upgrade span");
      assertEquals(1, appSec.requestsStarted.get(), "AppSec must track the real upgrade request");
      assertEquals(
          expectedStatus,
          responseStatus,
          "frame-only upgrades must honor the response policy; analyzed statuses: "
              + appSec.analyzedStatuses);
      assertEquals(singletonList(101), appSec.analyzedStatuses);
      if (blockHandshake) {
        assertEquals(403, serverSpan.getHttpStatusCode());
      } else {
        assertSame(serverSpan, AgentSpan.fromContext(delivered.get()));
        assertEquals("caller", Baggage.fromContext(delivered.get()).asMap().get("user.id"));
      }
      assertTraces(
          trace(
              span()
                  .id(serverSpan.getSpanId())
                  .root()
                  .operationName(Pattern.compile("netty\\.request"))
                  .type("web")));
    } finally {
      try {
        if (server != null) {
          server.close().syncUninterruptibly();
        }
        worker
            .shutdownGracefully(0, SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .syncUninterruptibly();
        acceptor
            .shutdownGracefully(0, SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .syncUninterruptibly();
      } finally {
        appSec.close();
      }
    }
  }

  @TableTest({
    "Scenario                   | Signal         | Headers sent | AppSec enabled | Inspect handshake",
    "full response              | response       | false        | false          | true             ",
    "streamed response          | response       | true         | false          | true             ",
    "failed response            | failure        | false        | false          | true             ",
    "failed last content        | failure        | true         | false          | true             ",
    "close before response      | close          | false        | false          | true             ",
    "close during response      | close          | true         | false          | true             ",
    "AppSec full response       | response       | false        | true           | true             ",
    "AppSec streamed response   | response       | true         | true           | true             ",
    "AppSec failed response     | failure        | false        | true           | true             ",
    "AppSec failed last content | failure        | true         | true           | true             ",
    "AppSec close before reply  | close          | false        | true           | true             ",
    "AppSec close during reply  | close          | true         | true           | true             ",
    "late request block         | request-block  | false        | true           | true             ",
    "rebound request block      | request-block  | false        | true           | false            ",
    "final response block       | response-block | false        | true           | true             "
  })
  void upgradeCompletesRequestsAndPreservesResponseAnalysis(
      String signal, boolean headersSent, boolean appSecEnabled, boolean inspectHandshake) {
    AtomicReference<ServerRequestContext> original = new AtomicReference<>();
    AtomicReference<Context> delivered = new AtomicReference<>();
    AtomicReference<ChannelHandlerContext> application = new AtomicReference<>();
    HttpServerCodec http1 = new HttpServerCodec();
    Http2FrameCodec http2 = Http2FrameCodecBuilder.forServer().build();
    Http2MultiplexHandler multiplexer =
        new Http2MultiplexHandler(
            new ChannelInitializer<Channel>() {
              @Override
              protected void initChannel(Channel stream) {
                stream.pipeline().addLast(new Http2StreamFrameToHttpObjectCodec(true));
                stream
                    .pipeline()
                    .addLast(
                        new SimpleChannelInboundHandler<HttpObject>() {
                          @Override
                          protected void channelRead0(
                              ChannelHandlerContext ctx, HttpObject message) {
                            if (message instanceof HttpRequest) {
                              application.set(ctx);
                              delivered.set(Context.current());
                            }
                          }
                        });
              }
            });
    HttpServerUpgradeHandler upgrade =
        new HttpServerUpgradeHandler(
            http1, protocol -> new Http2ServerUpgradeCodec(http2, multiplexer));
    ServerChannel listener = mock(ServerChannel.class);
    EmbeddedChannel connection =
        new EmbeddedChannel(
            http1,
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object message) {
                if (message instanceof HttpRequest) {
                  original.set(ServerRequestContext.currentRequest(ctx.channel()));
                }
                ctx.fireChannelRead(message);
              }
            },
            upgrade) {
          @Override
          public Channel parent() {
            return listener;
          }
        };
    AppSecCallbacks appSec = appSecEnabled ? new AppSecCallbacks(signal) : null;
    boolean separateAppSecRequests = appSecEnabled && inspectHandshake;
    try {
      if (!inspectHandshake) {
        // Model an upgrade without connection response inspection. The stream's HTTP object
        // codec still installs its own response handler.
        connection.pipeline().remove(MaybeBlockResponseHandler.class);
      }
      connection.writeInbound(
          copiedBuffer(
              "GET /upgrade HTTP/1.1\r\nHost: localhost\r\nAccept: text/plain\r\n"
                  + "Connection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\n"
                  + "HTTP2-Settings: AAMAAABkAAQAAP__\r\nBaggage: user.id=caller\r\n\r\n",
              US_ASCII));
      connection.runPendingTasks();

      assertNotNull(application.get(), "upgrade request must reach the HTTP/2 stream");
      ServerRequestContext upgradeRequest = original.get();
      assertNotNull(upgradeRequest);
      Channel stream = application.get().channel();
      ServerRequestContext request = ServerRequestContext.nextResponse(stream);
      assertNotNull(request);
      AgentSpan serverSpan = AgentSpan.fromContext(request.tracingContext());
      assertNull(ServerRequestContext.nextResponse(connection));
      assertNull(connection.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertSame(request.tracingContext(), delivered.get());
      assertEquals("caller", Baggage.fromContext(delivered.get()).asMap().get("user.id"));
      assertEquals("text/plain", request.acceptHeader());
      assertEquals(0, serverSpan.getDurationNano());
      if (separateAppSecRequests) {
        AgentSpan upgradeSpan = AgentSpan.fromContext(upgradeRequest.tracingContext());
        assertNotSame(upgradeRequest, request);
        assertNotSame(upgradeSpan.getRequestContext(), serverSpan.getRequestContext());
        assertNotSame(
            upgradeSpan.getRequestContext().getData(RequestContextSlot.APPSEC),
            serverSpan.getRequestContext().getData(RequestContextSlot.APPSEC));
        assertTrue(upgradeSpan.getDurationNano() > 0, "handoff must complete the upgrade span");
        assertEquals(2, appSec.requestsStarted.get(), "AppSec needs independent response analysis");
        assertEquals(singletonList(101), appSec.analyzedStatuses);
      } else {
        assertSame(upgradeRequest, request);
        if (appSecEnabled) {
          assertEquals(1, appSec.requestsStarted.get());
          assertTrue(appSec.analyzedStatuses.isEmpty());
        }
      }

      if (headersSent) {
        DefaultHttpResponse response = new DefaultHttpResponse(HTTP_1_1, OK);
        response.headers().set("x-handoff-response", "present");
        application.get().writeAndFlush(response);
        assertTrue(request.isResponseStarted());
        assertSame(request, ServerRequestContext.nextResponse(stream));
        assertEquals(0, serverSpan.getDurationNano());
      }
      if ("request-block".equals(signal)) {
        RequestContext requestContext = serverSpan.getRequestContext();
        assertNotNull(requestContext.getBlockResponseFunction());
        assertTrue(
            requestContext
                .getBlockResponseFunction()
                .tryCommitBlockingResponse(
                    requestContext.getTraceSegment(),
                    403,
                    BlockingContentType.NONE,
                    emptyMap(),
                    null));
      } else if ("close".equals(signal)) {
        stream.close();
      } else {
        if ("failure".equals(signal)) {
          stream
              .pipeline()
              .addFirst(
                  new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(
                        ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
                      release(message);
                      promise.setFailure(new IOException("response failed"));
                    }
                  });
        }
        HttpObject responseMessage = LastHttpContent.EMPTY_LAST_CONTENT;
        if (!headersSent) {
          DefaultFullHttpResponse fullResponse = new DefaultFullHttpResponse(HTTP_1_1, OK);
          fullResponse.headers().set("x-handoff-response", "present");
          responseMessage = fullResponse;
        }
        ChannelFuture response = application.get().writeAndFlush(responseMessage);
        connection.runPendingTasks();
        assertTrue(response.isDone());
        assertEquals(!"failure".equals(signal), response.isSuccess());
      }
      connection.runPendingTasks();

      assertTrue(connection.isOpen());
      assertNull(ServerRequestContext.nextResponse(connection));
      assertNull(ServerRequestContext.nextResponse(stream));
      assertNull(connection.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertNull(stream.attr(CONTEXT_ATTRIBUTE_KEY).get());
      assertTrue(serverSpan.getDurationNano() > 0);
      assertEquals("failure".equals(signal), serverSpan.isError());
      if (signal.endsWith("-block")) {
        assertEquals(403, serverSpan.getHttpStatusCode());
        assertFalse(stream.isOpen(), "blocking must close the stream");
      }
      if ("response-block".equals(signal)) {
        assertTrue(appSec.responseHeaderSeen.get());
      }
      if (appSecEnabled
          && (headersSent
              || "response".equals(signal)
              || "failure".equals(signal)
              || "response-block".equals(signal))) {
        assertEquals(
            inspectHandshake ? asList(101, 200) : singletonList(200), appSec.analyzedStatuses);
      }
      if (separateAppSecRequests) {
        assertTraces(
            trace(
                span()
                    .id(AgentSpan.fromContext(upgradeRequest.tracingContext()).getSpanId())
                    .root()
                    .operationName(Pattern.compile("netty\\.request"))
                    .type("web")),
            trace(
                span()
                    .id(serverSpan.getSpanId())
                    .root()
                    .operationName(Pattern.compile("netty\\.request"))
                    .type("web")
                    .error("failure".equals(signal))));
      } else {
        assertTraces(
            trace(
                span()
                    .id(serverSpan.getSpanId())
                    .root()
                    .operationName(Pattern.compile("netty\\.request"))
                    .type("web")
                    .error("failure".equals(signal))));
      }
    } finally {
      try {
        connection.finishAndReleaseAll();
      } finally {
        if (appSec != null) {
          appSec.close();
        }
      }
    }
  }

  private static final class AppSecCallbacks implements AutoCloseable {
    private final SubscriptionService subscriptions =
        (SubscriptionService) AgentTracer.get().getSubscriptionService(RequestContextSlot.APPSEC);
    private final boolean originalAppSecActive = ActiveSubsystems.APPSEC_ACTIVE;
    private final AtomicInteger requestsStarted = new AtomicInteger();
    private final List<Integer> analyzedStatuses = new ArrayList<>();
    private final AtomicBoolean responseHeaderSeen = new AtomicBoolean();

    private AppSecCallbacks(String signal) {
      subscriptions.registerCallback(
          EVENTS.requestStarted(),
          () -> {
            requestsStarted.incrementAndGet();
            return new Flow.ResultFlow<>(new Object());
          });
      subscriptions.registerCallback(
          EVENTS.responseStarted(),
          (requestContext, status) -> {
            analyzedStatuses.add(status);
            return Flow.ResultFlow.empty();
          });
      subscriptions.registerCallback(
          EVENTS.responseHeader(),
          (requestContext, name, value) -> {
            if ("x-handoff-response".equalsIgnoreCase(name) && "present".equals(value)) {
              responseHeaderSeen.set(true);
            }
          });
      subscriptions.registerCallback(
          EVENTS.responseHeaderDone(),
          requestContext ->
              (("response-block".equals(signal) && responseHeaderSeen.get())
                      || ("handshake-block".equals(signal) && analyzedStatuses.contains(101)))
                  ? new Flow.ResultFlow<Void>(null) {
                    @Override
                    public Action getAction() {
                      return new Action.RequestBlockingAction(403, BlockingContentType.NONE);
                    }
                  }
                  : Flow.ResultFlow.empty());
      ActiveSubsystems.APPSEC_ACTIVE = true;
    }

    @Override
    public void close() {
      subscriptions.reset();
      ActiveSubsystems.APPSEC_ACTIVE = originalAppSecActive;
    }
  }

  private static String readHttp1Headers(DataInputStream input) throws IOException {
    StringBuilder headers = new StringBuilder();
    while (true) {
      headers.append((char) input.readUnsignedByte());
      int length = headers.length();
      if (length >= 4 && headers.substring(length - 4).equals("\r\n\r\n")) {
        return headers.toString();
      }
    }
  }

  private static String readHttp2Body(DataInputStream input, OutputStream output)
      throws IOException {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    while (true) {
      // HTTP/2 frame header: 24-bit length, type, flags, reserved bit + 31-bit stream ID.
      // RFC 9113 §4.1: https://www.rfc-editor.org/rfc/rfc9113#section-4.1
      int length =
          input.readUnsignedByte() << 16 | input.readUnsignedByte() << 8 | input.readUnsignedByte();
      int type = input.readUnsignedByte();
      int flags = input.readUnsignedByte();
      int stream = input.readInt() & 0x7fffffff;
      byte[] payload = new byte[length];
      input.readFully(payload);
      if (type == 4 && (flags & 1) == 0) {
        output.write(new byte[] {0, 0, 0, 4, 1, 0, 0, 0, 0}); // SETTINGS acknowledgement.
        output.flush();
      } else if (type == 0 && stream == 1) {
        body.write(payload);
        if ((flags & 1) != 0) {
          return new String(body.toByteArray(), US_ASCII);
        }
      }
    }
  }
}
