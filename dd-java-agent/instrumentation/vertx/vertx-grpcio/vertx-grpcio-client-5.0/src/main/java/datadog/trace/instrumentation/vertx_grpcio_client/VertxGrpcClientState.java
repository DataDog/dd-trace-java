package datadog.trace.instrumentation.vertx_grpcio_client;

import static datadog.trace.instrumentation.grpc.client.GrpcClientDecorator.DECORATE;
import io.grpc.ClientCall;
import io.grpc.MethodDescriptor;
import io.grpc.Status;

/**
 * Bridges call creation to start and provides fallback span completion when the call fails.
 */
public final class VertxGrpcClientState {
  private final MethodDescriptor<?, ?> method;
  private volatile VertxGrpcClientListener<?> listener;

  public VertxGrpcClientState(MethodDescriptor<?, ?> method) {
    this.method = method;
  }

  public <RespT> VertxGrpcClientListener<RespT> start(ClientCall.Listener<RespT> delegate) {
    VertxGrpcClientListener<RespT> tracingListener =
        new VertxGrpcClientListener<>(delegate, DECORATE.startCall(method));
    listener = tracingListener;
    return tracingListener;
  }

  public void finishOnError(Throwable error) {
    VertxGrpcClientListener<?> tracingListener = listener;
    if (tracingListener != null) {
      tracingListener.finish(Status.fromThrowable(error));
    }
  }

  public VertxGrpcClientListener<?> listener() {
    return listener;
  }
}
