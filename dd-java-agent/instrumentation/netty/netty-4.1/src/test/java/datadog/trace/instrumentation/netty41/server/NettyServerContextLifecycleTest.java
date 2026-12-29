package datadog.trace.instrumentation.netty41.server;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CLIENT_PARENT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONTEXT_ATTRIBUTE_KEY;
import static io.netty.handler.codec.http.HttpMethod.GET;
import static io.netty.handler.codec.http.HttpResponseStatus.OK;
import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;
import static io.netty.util.ReferenceCountUtil.release;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.instrumentation.netty41.client.HttpClientTracingHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class NettyServerContextLifecycleTest extends AbstractInstrumentationTest {

  @Test
  void forwardingWithAChildSpanPreservesHandlerContextForDownstreamWork() {
    Baggage handlerBaggage = Baggage.create(singletonMap("handler", "handler-value"));
    AtomicReference<AgentSpan> serverSpan = new AtomicReference<>();
    AtomicReference<Context> downstreamContext = new AtomicReference<>();
    EmbeddedChannel client = new EmbeddedChannel(new HttpClientTracingHandler());
    EmbeddedChannel server =
        new EmbeddedChannel(
            new HttpServerTracingHandler(),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                serverSpan.set(AgentSpan.current());
                AgentSpan child = startSpan("test", "handler-child");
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
                downstreamContext.set(Context.current());
                client.writeOutbound(new DefaultFullHttpRequest(HTTP_1_1, GET, "/downstream"));
                release(client.readOutbound());
                ctx.fireChannelRead(msg);
              }
            });
    try {
      server.writeInbound(new DefaultFullHttpRequest(HTTP_1_1, GET, "/"));
      release(server.readInbound());

      assertNotNull(serverSpan.get());
      assertNotNull(downstreamContext.get());
      assertSame(serverSpan.get(), AgentSpan.fromContext(downstreamContext.get()));
      assertSame(handlerBaggage, Baggage.fromContext(downstreamContext.get()));
      assertSame(
          serverSpan.get(), AgentSpan.fromContext(client.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get()));
      assertSame(handlerBaggage, Baggage.fromContext(client.attr(CONTEXT_ATTRIBUTE_KEY).get()));
    } finally {
      client.writeInbound(new DefaultFullHttpResponse(HTTP_1_1, OK));
      release(client.readInbound());
      server.writeOutbound(new DefaultFullHttpResponse(HTTP_1_1, OK));
      release(server.readOutbound());
      client.finishAndReleaseAll();
      server.finishAndReleaseAll();
    }
  }
}
