import datadog.trace.instrumentation.grpc.testing.GrpcStreamingTest
import datadog.trace.instrumentation.grpc.testing.GrpcTest
import datadog.trace.instrumentation.grpc.testing.GrpcTestServer
import io.grpc.BindableService

import java.util.concurrent.Executor

class VertxGrpcClientTest extends GrpcTest {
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

  /** The server here is a plain grpc-java server; its AppSec reporting is covered by the grpc-1.5 and Vert.x server suites. */
  @Override
  protected boolean testAppSecBlockFailure() {
    false
  }

  @Override
  protected GrpcTestServer startServer(BindableService service, Executor executor) {
    new VertxGrpcClientTestServer(service, executor)
  }
}

class VertxGrpcClientMessageForkedTest extends VertxGrpcClientTest {
  @Override
  protected boolean hasClientMessageSpans() {
    true
  }
}

class VertxGrpcClientStreamingTest extends GrpcStreamingTest {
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
    new VertxGrpcClientTestServer(service, executor)
  }

  @Override
  protected List<Boolean> directExecutorCases() {
    [false, true]
  }
}

class VertxGrpcClientStreamingMessageForkedTest extends VertxGrpcClientStreamingTest {
  @Override
  protected boolean hasClientMessageSpans() {
    true
  }
}
