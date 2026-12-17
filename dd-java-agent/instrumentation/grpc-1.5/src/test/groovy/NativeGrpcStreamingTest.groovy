import datadog.trace.instrumentation.grpc.testing.GrpcStreamingTest
import datadog.trace.instrumentation.grpc.testing.GrpcTestServer
import io.grpc.BindableService

import java.util.concurrent.Executor

abstract class NativeGrpcStreamingTest extends GrpcStreamingTest {
  @Override
  protected GrpcTestServer startServer(BindableService service, Executor executor) {
    NativeGrpcTestServer.inProcess(service, executor)
  }

  @Override
  protected List<Boolean> directExecutorCases() {
    [false, true]
  }
}

class GrpcStreamingV0Test extends NativeGrpcStreamingTest {

  @Override
  int version() {
    return 0
  }

  @Override
  protected String clientOperation() {
    return "grpc.client"
  }

  @Override
  protected String serverOperation() {
    return "grpc.server"
  }
}

class GrpcStreamingV1ForkedTest extends NativeGrpcStreamingTest {

  @Override
  int version() {
    return 1
  }

  @Override
  protected String clientOperation() {
    return "grpc.client.request"
  }

  @Override
  protected String serverOperation() {
    return "grpc.server.request"
  }
}

class GrpcStreamingClientMessageEnabledTest extends GrpcStreamingV0Test {
  @Override
  protected boolean hasClientMessageSpans() {
    true
  }
}
