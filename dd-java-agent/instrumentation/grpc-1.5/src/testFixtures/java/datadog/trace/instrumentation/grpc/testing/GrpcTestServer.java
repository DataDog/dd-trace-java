package datadog.trace.instrumentation.grpc.testing;

import io.grpc.Channel;

public interface GrpcTestServer extends AutoCloseable {
  Channel getChannel();

  int getPort();

  @Override
  void close() throws InterruptedException;
}
