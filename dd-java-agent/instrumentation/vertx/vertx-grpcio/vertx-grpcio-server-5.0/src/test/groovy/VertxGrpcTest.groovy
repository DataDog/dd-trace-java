import datadog.trace.instrumentation.grpc.testing.GrpcStreamingTest
import datadog.trace.instrumentation.grpc.testing.GrpcTest
import datadog.trace.instrumentation.grpc.testing.GrpcTestServer
import io.grpc.BindableService
import io.grpc.ClientInterceptor
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.vertx.core.Vertx
import io.vertx.core.http.HttpServer
import io.vertx.core.http.HttpServerOptions
import io.vertx.grpcio.server.GrpcIoServer
import io.vertx.grpcio.server.GrpcIoServiceBridge

import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

class VertxGrpcTest extends GrpcTest {
  @Override
  int version() {
    0
  }

  @Override
  protected String clientOperation() {
    "grpc.client"
  }

  @Override
  protected String serverOperation() {
    "grpc.server"
  }

  @Override
  protected boolean isDataStreamsEnabled() {
    true
  }

  @Override
  protected GrpcTestServer startServer(BindableService service, Executor executor) {
    new VertxGrpcTestServer(service)
  }
}

class VertxGrpcStreamingTest extends GrpcStreamingTest {
  @Override
  int version() {
    0
  }

  @Override
  protected String clientOperation() {
    "grpc.client"
  }

  @Override
  protected String serverOperation() {
    "grpc.server"
  }

  @Override
  protected GrpcTestServer startServer(BindableService service, Executor executor) {
    new VertxGrpcTestServer(service)
  }
}

final class VertxGrpcTestServer implements GrpcTestServer {
  final Vertx vertx = Vertx.vertx()
  private final HttpServer server
  final ManagedChannel channel

  VertxGrpcTestServer(BindableService service, ClientInterceptor... interceptors) {
    try {
      def grpc = GrpcIoServer.server(vertx)
      GrpcIoServiceBridge.bridge(service).bind(grpc)
      server = vertx.createHttpServer(new HttpServerOptions().setHost("127.0.0.1").setPort(0))
        .requestHandler(grpc).listen().await(10, TimeUnit.SECONDS)
      channel = ManagedChannelBuilder.forAddress("localhost", port).usePlaintext().intercept(interceptors).build()
    } catch (Exception error) {
      vertx.close().await(10, TimeUnit.SECONDS)
      throw error
    }
  }

  @Override
  int getPort() {
    server.actualPort()
  }

  @Override
  void close() {
    try {
      channel.shutdownNow().awaitTermination(10, TimeUnit.SECONDS)
    } finally {
      vertx.close().await(10, TimeUnit.SECONDS)
    }
  }
}
