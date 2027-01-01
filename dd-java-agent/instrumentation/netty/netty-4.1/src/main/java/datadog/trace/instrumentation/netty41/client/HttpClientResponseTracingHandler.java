package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_METHOD;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CLIENT_PARENT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONTEXT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.HTTP_CLIENT_UPGRADED_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.client.NettyHttpClientDecorator.DECORATE;
import static io.netty.handler.codec.http.HttpMethod.CONNECT;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.Attribute;

@ChannelHandler.Sharable
public class HttpClientResponseTracingHandler extends ChannelInboundHandlerAdapter {
  public static final HttpClientResponseTracingHandler INSTANCE =
      new HttpClientResponseTracingHandler();

  private static final ThreadLocal<AgentSpan> CALLBACK_SPAN = new ThreadLocal<>();

  /** Returns whether the span's informational response is being delivered on this thread. */
  public static boolean isCallbackSpan(AgentSpan span) {
    return CALLBACK_SPAN.get() == span;
  }

  @Override
  public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
    final Attribute<Context> parentAttr = ctx.channel().attr(CLIENT_PARENT_ATTRIBUTE_KEY);
    final Context parentContext = parentAttr.get();
    final AgentSpan storedParent = AgentSpan.fromContext(parentContext);
    final AgentSpan parent = storedParent == null ? noopSpan() : storedParent;
    final Attribute<Context> contextAttr = ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY);
    final Context storedContext = contextAttr.get();
    final AgentSpan span = AgentSpan.fromContext(storedContext);
    final boolean hasClientSpan = span != null && span != parent;
    final Context callbackContext =
        storedParent != null
            ? parentContext
            : storedContext == null ? parent : storedContext.with(parent);

    final HttpResponse response = msg instanceof HttpResponse ? (HttpResponse) msg : null;
    final int status = response == null ? 0 : response.status().code();
    final boolean websocketUpgrade =
        status == HttpResponseStatus.SWITCHING_PROTOCOLS.code()
            && response
                .headers()
                .containsValue(HttpHeaderNames.UPGRADE, HttpHeaderValues.WEBSOCKET, true);
    final boolean upgraded =
        websocketUpgrade
            || (hasClientSpan
                && status >= 200
                && status < 300
                && CONNECT.name().equals(span.getTag(HTTP_METHOD)));
    if (upgraded) {
      // WebSocket and CONNECT retain context until the next HTTP request or channel close.
      ctx.channel().attr(HTTP_CLIENT_UPGRADED_ATTRIBUTE_KEY).set(Boolean.TRUE);
    }
    final boolean finishSpan = hasClientSpan && (status >= 200 || upgraded);

    if (finishSpan) {
      // Keep the parent context for body chunks arriving after the client span finishes.
      contextAttr.set(callbackContext);
      try (final ContextScope scope = storedContext.attach()) {
        DECORATE.onResponse(span, response);
        DECORATE.beforeFinish(span);
        span.finish();
      }
    }

    // Informational responses retain the client span for completion, but fire-method advice must
    // leave their callbacks under the parent, including when downstream handlers forward again.
    final boolean informational = hasClientSpan && !finishSpan;
    final AgentSpan previousCallback = informational ? CALLBACK_SPAN.get() : null;
    if (informational) {
      CALLBACK_SPAN.set(span);
    }
    try (final ContextScope scope = callbackContext.attach()) {
      // Clear completed HTTP exchanges before callbacks can start the next request.
      // The attached scope keeps this response's context active during delivery.
      if (msg instanceof LastHttpContent
          && (finishSpan || span == parent)
          && !ctx.channel().hasAttr(HTTP_CLIENT_UPGRADED_ATTRIBUTE_KEY)) {
        contextAttr.set(null);
        parentAttr.set(null);
      }
      ctx.fireChannelRead(msg);
    } finally {
      if (informational) {
        if (previousCallback == null) {
          CALLBACK_SPAN.remove();
        } else {
          CALLBACK_SPAN.set(previousCallback);
        }
      }
    }
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
    // Upgraded protocols can recover from errors, so retain context until the channel closes.
    final Context callbackContext =
        finishExchange(ctx, cause, !ctx.channel().hasAttr(HTTP_CLIENT_UPGRADED_ATTRIBUTE_KEY));
    try (final ContextScope scope = callbackContext.attach()) {
      super.exceptionCaught(ctx, cause);
    }
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    final Context callbackContext = finishExchange(ctx, null, true);
    try (final ContextScope scope = callbackContext.attach()) {
      super.channelInactive(ctx);
    }
  }

  private static Context finishExchange(ChannelHandlerContext ctx, Throwable cause, boolean clear) {
    // Clear HTTP exchange state before callbacks can start the next request.
    final Attribute<Context> parentAttr = ctx.channel().attr(CLIENT_PARENT_ATTRIBUTE_KEY);
    final Context parentContext = clear ? parentAttr.getAndSet(null) : parentAttr.get();
    final AgentSpan storedParent = AgentSpan.fromContext(parentContext);
    final AgentSpan parent = storedParent == null ? noopSpan() : storedParent;
    final Attribute<Context> contextAttr = ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY);
    final Context storedContext = clear ? contextAttr.getAndSet(null) : contextAttr.get();
    final AgentSpan span = AgentSpan.fromContext(storedContext);

    if (span != null && span != parent) {
      try (final ContextScope scope = storedContext.attach()) {
        if (cause != null) {
          DECORATE.onError(span, cause);
        }
        DECORATE.beforeFinish(span);
        span.finish();
      }
    }
    return storedParent != null
        ? parentContext
        : storedContext == null ? parent : storedContext.with(parent);
  }
}
