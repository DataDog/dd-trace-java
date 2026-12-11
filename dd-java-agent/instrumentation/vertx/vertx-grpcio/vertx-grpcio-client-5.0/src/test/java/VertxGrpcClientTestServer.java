import static java.util.concurrent.TimeUnit.SECONDS;
import datadog.trace.instrumentation.grpc.testing.GrpcTestServer;
import io.grpc.BindableService;
import io.grpc.Channel;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.vertx.core.Vertx;
import io.vertx.core.net.SocketAddress;
import io.vertx.grpcio.client.GrpcIoClient;
import io.vertx.grpcio.client.GrpcIoClientChannel;
import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeoutException;

final class VertxGrpcClientTestServer implements GrpcTestServer {
  private static final int TIMEOUT_SECONDS = 10;
  private final Vertx vertx;
  private final Server server;
  private final Channel channel;

  VertxGrpcClientTestServer(BindableService service, Executor executor)
      throws IOException,
      InterruptedException {
    server = NettyServerBuilder.forPort(0).addService(service).executor(executor).build();
    vertx = Vertx.vertx();
    try {
      server.start();
      channel = newChannel(vertx, getPort());
    } catch (IOException | RuntimeException error) {
      close();
      throw error;
    }
  }

  static Channel newChannel(Vertx vertx, int port) {
    return new GrpcIoClientChannel(
        GrpcIoClient.client(vertx),
        SocketAddress.inetSocketAddress(port, "localhost")
    );
  }

  @Override
  public Channel getChannel() {
    return channel;
  }

  @Override
  public int getPort() {
    return server.getPort();
  }

  @Override
  public void close() throws InterruptedException {
    try {
      closeVertx(vertx);
    } finally {
      server.shutdownNow().awaitTermination(TIMEOUT_SECONDS, SECONDS);
    }
  }

  static void closeVertx(Vertx vertx) {
    try {
      vertx.close().await(TIMEOUT_SECONDS, SECONDS);
    } catch (TimeoutException error) {
      throw new AssertionError(error);
    }
  }
}
