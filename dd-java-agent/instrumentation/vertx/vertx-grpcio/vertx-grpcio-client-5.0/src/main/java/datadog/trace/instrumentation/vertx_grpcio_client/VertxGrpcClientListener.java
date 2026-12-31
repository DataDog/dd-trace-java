package datadog.trace.instrumentation.vertx_grpcio_client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.instrumentation.grpc.client.GrpcClientDecorator.DECORATE;
import static java.util.Collections.singleton;
import datadog.context.ContextScope;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import io.grpc.ClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.Metadata;
import io.grpc.Status;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.net.SocketAddress;
import io.vertx.core.transport.Transport;
import io.vertx.grpc.client.GrpcClientRequest;
import java.net.InetSocketAddress;

/**
 * Activates the client span for callbacks and records the final status and peer.
 */
public final class VertxGrpcClientListener<T>
    extends ForwardingClientCallListener.SimpleForwardingClientCallListener<T>
{
  private static final boolean TRACE_MESSAGES =
      InstrumenterConfig.get().isIntegrationEnabled(singleton("grpc-message"), false);
  private final AgentSpan span;
  private volatile InetSocketAddress peer;

  VertxGrpcClientListener(ClientCall.Listener<T> delegate, AgentSpan span) {
    super(delegate);
    this.span = span;
  }

  public AgentSpan span() {
    return span;
  }

  @Override
  public void onHeaders(Metadata headers) {
    try (ContextScope scope = activateSpan(span)) {
      super.onHeaders(headers);
    }
  }

  @Override
  public void onMessage(T message) {
    try (ContextScope scope = activateSpan(span)) {
      AgentSpan messageSpan = TRACE_MESSAGES ? DECORATE.startMessage(span) : null;
      if (messageSpan == null) {
        super.onMessage(message);
        return;
      }
      try (ContextScope messageScope = activateSpan(messageSpan)) {
        super.onMessage(message);
      } finally {
        messageSpan.finish();
      }
    }
  }

  @Override
  public void onReady() {
    try (ContextScope scope = activateSpan(span)) {
      super.onReady();
    }
  }

  @Override
  public void onClose(Status status, Metadata trailers) {
    try (ContextScope scope = activateSpan(span)) {
      try {
        super.onClose(status, trailers);
      } finally {
        finish(status);
      }
    }
  }

  public void finish(Status status) {
    if (span.phasedFinish()) {
      try {
        DECORATE.onPeerConnection(span, peer);
        DECORATE.onClose(span, status);
        DECORATE.beforeFinish(span);
      } finally {
        span.publish();
      }
    }
  }

  public void capturePeer(GrpcClientRequest<?, ?> request) {
    try {
      HttpConnection connection = request == null ? null : request.connection();
      SocketAddress address = connection == null ? null : connection.remoteAddress();
      if (address != null && address.isInetSocket()) {
        peer = (InetSocketAddress) Transport.NIO.implementation().convert(address);
      }
    } catch (Throwable ignored) {
      // Peer discovery is best effort.
    }
  }
}
