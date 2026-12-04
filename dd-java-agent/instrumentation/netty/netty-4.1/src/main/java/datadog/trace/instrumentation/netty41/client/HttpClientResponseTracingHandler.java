package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CLIENT_PARENT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONTEXT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.client.NettyHttpClientDecorator.DECORATE;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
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
    final LogicalTask call = NettyHttpClientDecorator.remoteCall(ctx.channel());
    if (call != null) {
      call.markRemoteOutput();
      if (msg instanceof LastHttpContent) {
        call.markRemoteClosed();
      }
    }
    final Attribute<AgentSpan> parentAttr = ctx.channel().attr(CLIENT_PARENT_ATTRIBUTE_KEY);
    parentAttr.setIfAbsent(noopSpan());
    final AgentSpan parent = parentAttr.get();
    final Context storedContext = ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY).get();
    final AgentSpan span = AgentSpan.fromContext(storedContext);

    // Set parent context back to maintain the same functionality as getAndSet(parent)
    if (storedContext != null) {
      ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY).set(storedContext.with(parent));
    }

    if (span != null) {
      final boolean finishSpan =
          msg instanceof HttpResponse
              && (!HttpResponseStatus.SWITCHING_PROTOCOLS.equals(((HttpResponse) msg).status())
                  || "websocket"
                      .equals(((HttpResponse) msg).headers().get(HttpHeaderNames.UPGRADE)));
      if (finishSpan) {
        try (final ContextScope scope = activate(span, call)) {
          DECORATE.onResponse(span, (HttpResponse) msg);
          DECORATE.beforeFinish(span);
          span.finish();
        }
      } else {
        if (storedContext != null) {
          ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY).set(storedContext);
        }
      }
    }

    // We want the callback in the scope of the parent, not the client span
    try (final ContextScope scope = activate(parent, call)) {
      ctx.fireChannelRead(msg);
    }
  }

  @Override
  public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
    final LogicalTask call = NettyHttpClientDecorator.remoteCall(ctx.channel());
    try {
      super.channelReadComplete(ctx);
    } finally {
      // the read that delivered the last content ends here: no later event belongs to the call
      if (call != null && call.isRemoteClosed()) {
        releaseCall(ctx);
      }
    }
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
    final LogicalTask call = NettyHttpClientDecorator.remoteCall(ctx.channel());
    if (call != null) {
      call.markRemoteClosed();
    }
    final Attribute<AgentSpan> parentAttr = ctx.channel().attr(CLIENT_PARENT_ATTRIBUTE_KEY);
    parentAttr.setIfAbsent(noopSpan());
    final AgentSpan parent = parentAttr.get();
    final Context storedContext = ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY).get();
    final AgentSpan span = AgentSpan.fromContext(storedContext);

    // Set parent context back to maintain the same functionality as getAndSet(parent)
    if (storedContext != null) {
      ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY).set(storedContext.with(parent));
    }

    if (span != null) {
      // If an exception is passed to this point, it likely means it was unhandled and the
      // client span won't be finished with a proper response, so we should finish the span here.
      try (final ContextScope scope = activate(span, call)) {
        DECORATE.onError(span, cause);
        DECORATE.beforeFinish(span);
        span.finish();
      }
    }
    // We want the callback in the scope of the parent, not the client span
    try (final ContextScope scope = activate(parent, call)) {
      super.exceptionCaught(ctx, cause);
    }
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    final LogicalTask call = NettyHttpClientDecorator.remoteCall(ctx.channel());
    if (call != null) {
      call.markRemoteClosed();
    }
    final Attribute<AgentSpan> parentAttr = ctx.channel().attr(CLIENT_PARENT_ATTRIBUTE_KEY);
    parentAttr.setIfAbsent(noopSpan());
    final AgentSpan parent = parentAttr.get();
    final Context storedContext = ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY).get();
    final AgentSpan span = AgentSpan.fromContext(storedContext);

    // Set parent context back to maintain the same functionality  as getAndSet(parent)
    if (storedContext != null) {
      ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY).set(storedContext.with(parent));
    }

    if (span != null && span != parent) {
      try (final ContextScope scope = activate(span, call)) {
        DECORATE.beforeFinish(span);
        span.finish();
      }
    }
    // We want the callback in the scope of the parent, not the client span
    try (final ContextScope scope = activate(parent, call)) {
      super.channelInactive(ctx);
    } finally {
      if (call != null) {
        releaseCall(ctx);
      }
    }
  }

  /** The call's last delivery ran: later events of the channel do not belong to the call. */
  private static void releaseCall(final ChannelHandlerContext ctx) {
    NettyHttpClientDecorator.clearRemoteCall(ctx.channel());
  }

  /**
   * Activates {@code span}; of a sampled call, the callback also runs in the call's CPA task
   * instead of the root segment a task-less event loop thread would give it.
   */
  private static ContextScope activate(final AgentSpan span, final LogicalTask call) {
    return call != null ? LogicalTasks.attachRemoteCall(span, call) : activateSpan(span);
  }
}
