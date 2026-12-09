package datadog.trace.instrumentation.netty41;

import static datadog.trace.instrumentation.netty41.AttributeKeys.CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.HTTP2_CONNECTION_CODEC_ATTRIBUTE_KEY;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;

/** Releases the captured connect context when no request will consume it. */
public final class ConnectContinuationCleanup implements ChannelFutureListener {
  private static final ChannelFutureListener RELEASE_ON_CLOSE = future -> cancel(future.channel());
  private static final ConnectContinuationCleanup CONNECT = new ConnectContinuationCleanup(false);
  private static final ConnectContinuationCleanup HTTP2_CONNECT =
      new ConnectContinuationCleanup(true);

  private final boolean nativeHttp2;

  private ConnectContinuationCleanup(boolean nativeHttp2) {
    this.nativeHttp2 = nativeHttp2;
  }

  public static ConnectContinuationCleanup forChannel(Channel channel) {
    return Boolean.TRUE.equals(channel.attr(HTTP2_CONNECTION_CODEC_ATTRIBUTE_KEY).get())
        ? HTTP2_CONNECT
        : CONNECT;
  }

  public void register(Channel channel, ChannelFuture future) {
    if (future == null) {
      cancel(channel);
    } else {
      addListener(future, this);
    }
  }

  @Override
  public void operationComplete(final ChannelFuture future) {
    if (future.isSuccess()) {
      Channel channel = future.channel();
      if (nativeHttp2) {
        cancel(channel);
      } else {
        // A peer can close during protocol negotiation, before a request can take the context.
        addListener(channel.closeFuture(), RELEASE_ON_CLOSE);
      }
    } else if (nativeHttp2 && future.isCancelled()) {
      cancel(future.channel());
    }
    // Failed connects are left for ChannelFutureListenerInstrumentation, which creates the
    // netty.connect error span under this continuation.
  }

  private static void addListener(ChannelFuture future, ChannelFutureListener listener) {
    // The cleanup listener may run long after a request has already consumed the context.
    boolean captureEnabled = Context.isCaptureEnabled();
    Context.setCaptureEnabled(false);
    try {
      future.addListener(listener);
    } finally {
      Context.setCaptureEnabled(captureEnabled);
    }
  }

  /** Takes and releases any connect continuation still stored on the channel. */
  public static void cancel(final Channel channel) {
    if (channel == null || !channel.hasAttr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY)) {
      return;
    }
    final ContextContinuation continuation =
        channel.attr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY).getAndRemove();
    if (continuation != null) {
      continuation.release();
    }
  }
}
