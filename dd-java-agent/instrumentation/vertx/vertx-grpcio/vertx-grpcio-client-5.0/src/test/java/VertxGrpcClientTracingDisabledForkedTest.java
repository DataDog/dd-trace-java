import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.SORT_BY_START_TIME;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.api.DDSpanTypes.HTTP_CLIENT;
import static datadog.trace.api.DDSpanTypes.RPC;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.concurrent.TimeUnit.SECONDS;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import example.GreeterGrpc;
import example.Helloworld;
import io.grpc.stub.StreamObserver;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

@WithConfig(key = "trace.vertx-grpcio-client.enabled", value = "false")
class VertxGrpcClientTracingDisabledForkedTest extends AbstractInstrumentationTest {
  @Test
  void fallsBackToHttpTracingWhenGrpcClientTracingIsDisabled() throws Exception {
    GreeterGrpc.GreeterImplBase service =
        new GreeterGrpc.GreeterImplBase() {
          @Override
          public void sayHello(
              Helloworld.Request request, StreamObserver<Helloworld.Response> observer) {
            observer.onNext(Helloworld.Response.getDefaultInstance());
            observer.onCompleted();
          }
        };

    try (VertxGrpcClientTestServer server = new VertxGrpcClientTestServer(service, Runnable::run)) {
      AgentSpan parent = startSpan("test", "parent");
      try (ContextScope ignored = activateSpan(parent)) {
        GreeterGrpc.newBlockingStub(server.getChannel())
            .withDeadlineAfter(10, SECONDS)
            .sayHello(Helloworld.Request.getDefaultInstance());
      } finally {
        parent.finish();
      }
      // The server receives the trace propagated by the HTTP client span.
      assertTraces(
          trace(
              SORT_BY_START_TIME,
              span().root().operationName("parent"),
              span()
                  .childOfPrevious()
                  .operationName(Pattern.compile("netty\\.client\\.request"))
                  .type(HTTP_CLIENT)),
          trace(
              SORT_BY_START_TIME,
              span()
                  .traceId(parent.getTraceId())
                  .operationName(Pattern.compile("grpc\\.server"))
                  .type(RPC),
              span().childOfPrevious().operationName(Pattern.compile("grpc\\.message")).type(RPC)));
    }
  }
}
