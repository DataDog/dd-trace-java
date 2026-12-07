package datadog.trace.instrumentation.grpc.testing;

import io.grpc.ManagedChannel;

public interface GrpcTestServer extends AutoCloseable {
  ManagedChannel getChannel();

  int getPort();

  @Override
  void close() throws InterruptedException;
}
