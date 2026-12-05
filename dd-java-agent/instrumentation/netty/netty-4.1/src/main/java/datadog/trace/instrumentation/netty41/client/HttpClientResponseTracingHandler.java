package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CLIENT_PARENT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONTEXT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.HTTP_CLIENT_UPGRADED_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.client.NettyHttpClientDecorator.DECORATE;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.Attribute;

@ChannelHandler.Sharable
public class HttpClientResponseTracingHandler extends ChannelInboundHandlerAdapter {
  public static final HttpClientResponseTracingHandler INSTANCE =
      new HttpClientResponseTracingHandler();

  @Override
  public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
    final Attribute<AgentSpan> parentAttr = ctx.channel().attr(CLIENT_PARENT_ATTRIBUTE_KEY);
    parentAttr.setIfAbsent(noopSpan());
    final AgentSpan parent = parentAttr.get();
    final Attribute<Context> contextAttr = ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY);
    final Context storedContext = contextAttr.get();
    final AgentSpan span = AgentSpan.fromContext(storedContext);
    final Context callbackContext = storedContext == null ? parent : storedContext.with(parent);

    final HttpResponse response = msg instanceof HttpResponse ? (HttpResponse) msg : null;
    final boolean websocketUpgrade =
        response != null
            && HttpResponseStatus.SWITCHING_PROTOCOLS.equals(response.status())
            && "websocket".equals(response.headers().get(HttpHeaderNames.UPGRADE));
    if (websocketUpgrade) {
      ctx.channel().attr(HTTP_CLIENT_UPGRADED_ATTRIBUTE_KEY).set(Boolean.TRUE);
    }
    final boolean finishSpan =
        span != null && response != null && (response.status().code() >= 200 || websocketUpgrade);

    // Response body chunks can arrive after the client span finishes, so retain the parent
    // context on the channel. Leave untracked channels without stored exchange state.
    if (storedContext != null && (span == null || finishSpan)) {
      contextAttr.set(callbackContext);
    }
    if (finishSpan) {
      try (final ContextScope scope = storedContext.attach()) {
        DECORATE.onResponse(span, response);
        DECORATE.beforeFinish(span);
        span.finish();
      }
    }

    // Clear the completed exchange before callbacks can start the next request.
    // The attached scope keeps this response's context active during delivery.
    try (final ContextScope scope = callbackContext.attach()) {
      if (msg instanceof LastHttpContent
          && (finishSpan || span == parent)
          && !ctx.channel().hasAttr(HTTP_CLIENT_UPGRADED_ATTRIBUTE_KEY)) {
        contextAttr.set(null);
        parentAttr.set(null);
      }
      ctx.fireChannelRead(msg);
    }
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
    final AgentSpan parent = ctx.channel().attr(CLIENT_PARENT_ATTRIBUTE_KEY).getAndSet(null);
    final Context storedContext = ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY).getAndSet(null);
    final AgentSpan span = AgentSpan.fromContext(storedContext);
    final AgentSpan callbackSpan = parent == null ? noopSpan() : parent;
    final Context callbackContext =
        storedContext == null ? callbackSpan : storedContext.with(callbackSpan);

    if (span != null && span != parent) {
      // If an exception is passed to this point, it likely means it was unhandled and the
      // client span won't be finished with a proper response, so we should finish the span here.
      try (final ContextScope scope = storedContext.attach()) {
        DECORATE.onError(span, cause);
        DECORATE.beforeFinish(span);
        span.finish();
      }
    }
    // Exchange state is already cleared, so callbacks can safely start another request.
    try (final ContextScope scope = callbackContext.attach()) {
      super.exceptionCaught(ctx, cause);
    }
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    final AgentSpan parent = ctx.channel().attr(CLIENT_PARENT_ATTRIBUTE_KEY).getAndSet(null);
    final Context storedContext = ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY).getAndSet(null);
    final AgentSpan span = AgentSpan.fromContext(storedContext);
    final AgentSpan callbackSpan = parent == null ? noopSpan() : parent;
    final Context callbackContext =
        storedContext == null ? callbackSpan : storedContext.with(callbackSpan);

    if (span != null && span != parent) {
      try (final ContextScope scope = storedContext.attach()) {
        DECORATE.beforeFinish(span);
        span.finish();
      }
    }
    try (final ContextScope scope = callbackContext.attach()) {
      super.channelInactive(ctx);
    }
  }
}
