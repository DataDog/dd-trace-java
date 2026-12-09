import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.SORT_BY_START_TIME;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.api.DDSpanTypes.RPC;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.InstrumentationTags.GRPC_STATUS_CODE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.core.DDSpan;
import example.GreeterGrpc;
import example.Helloworld;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.SocketAddress;
import io.vertx.grpc.client.GrpcClientRequest;
import io.vertx.grpcio.client.GrpcIoClient;
import io.vertx.grpcio.client.GrpcIoClientChannel;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class VertxGrpcClientLifecycleTest extends AbstractInstrumentationTest {
  private static final int TIMEOUT_SECONDS = 10;

  @Test
  void tracesGrpcCallWithoutAnHttpSpan() throws Exception {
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
        ClientCall<Helloworld.Request, Helloworld.Response> call = newCall(server.getChannel());
        assertEquals(
            Status.Code.OK, sendUnaryRequest(call).get(TIMEOUT_SECONDS, SECONDS).getCode());
      } finally {
        parent.finish();
      }

      DDSpan client = assertClientSpan(Status.Code.OK, 2);
      assertTraces(
          trace(
              SORT_BY_START_TIME,
              span().root().operationName("parent"),
              span().childOfPrevious().id(client.getSpanId()).type(RPC)),
          trace(
              SORT_BY_START_TIME,
              span()
                  .childOf(client.getSpanId())
                  .traceId(client.getTraceId())
                  .operationName(Pattern.compile("grpc\\.server"))
                  .type(RPC),
              span().childOfPrevious().operationName(Pattern.compile("grpc\\.message")).type(RPC)));
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = Status.Code.class,
      names = {"OK", "CANCELLED", "DEADLINE_EXCEEDED"})
  void finishesOnlyWhenTheCallEnds(Status.Code outcome) throws Exception {
    CompletableFuture<StreamObserver<Helloworld.Response>> pendingReply = new CompletableFuture<>();
    GreeterGrpc.GreeterImplBase service =
        new GreeterGrpc.GreeterImplBase() {
          @Override
          public void sayHello(
              Helloworld.Request request, StreamObserver<Helloworld.Response> observer) {
            pendingReply.complete(observer);
          }
        };

    try (VertxGrpcClientTestServer server = new VertxGrpcClientTestServer(service, Runnable::run)) {
      ClientCall<Helloworld.Request, Helloworld.Response> call = newCall(server.getChannel());
      CompletableFuture<Status> result = sendUnaryRequest(call);
      StreamObserver<Helloworld.Response> reply = pendingReply.get(TIMEOUT_SECONDS, SECONDS);
      tracer.flush();
      assertTrue(writer.isEmpty(), "The client span must stay open after half-close");

      switch (outcome) {
        case OK:
          reply.onNext(Helloworld.Response.newBuilder().setMessage("hello").build());
          reply.onCompleted();
          break;
        case CANCELLED:
          call.cancel("cancelled by the caller", null);
          break;
        case DEADLINE_EXCEEDED:
          reply.onError(Status.DEADLINE_EXCEEDED.asRuntimeException());
          break;
        default:
          throw new AssertionError(outcome);
      }

      assertEquals(outcome, result.get(TIMEOUT_SECONDS, SECONDS).getCode());
      assertClientSpan(outcome, 2);
    }
  }

  @ParameterizedTest(name = "TLS enabled = {0}")
  @ValueSource(booleans = {false, true})
  void reportsAConnectionClosedBeforeRequestAcquisition(boolean ssl) throws Exception {
    Vertx vertx = Vertx.vertx();
    try {
      // Close after the HTTP/2 preface or TLS ClientHello, without completing negotiation.
      Promise<Void> peerClosed = Promise.promise();
      NetServer peer =
          vertx
              .createNetServer()
              .connectHandler(
                  socket -> socket.handler(data -> socket.close().onComplete(peerClosed)))
              .listen(0, "127.0.0.1")
              .await(TIMEOUT_SECONDS, SECONDS);
      Channel channel =
          new GrpcIoClientChannel(
              GrpcIoClient.client(
                  vertx,
                  new HttpClientOptions()
                      .setHttp2ClearTextUpgrade(false)
                      .setSsl(ssl)
                      .setUseAlpn(ssl)),
              SocketAddress.inetSocketAddress(peer.actualPort(), "127.0.0.1"));
      ClientCall<Helloworld.Request, Helloworld.Response> call = newCall(channel);
      assertEquals(
          Status.Code.UNAVAILABLE, sendUnaryRequest(call).get(TIMEOUT_SECONDS, SECONDS).getCode());
      peerClosed.future().await(TIMEOUT_SECONDS, SECONDS);
      assertClientSpan(Status.Code.UNAVAILABLE, 1);
    } finally {
      VertxGrpcClientTestServer.closeVertx(vertx);
    }
  }

  @Test
  void reportsConnectionFailureAfterCancellingAPendingRequest() throws Exception {
    Promise<GrpcClientRequest<Helloworld.Request, Helloworld.Response>> pending = Promise.promise();
    Channel channel = pendingChannel(pending);
    ClientCall<Helloworld.Request, Helloworld.Response> call = newCall(channel);
    CompletableFuture<Status> result = sendUnaryRequest(call);
    call.cancel("cancelled by the caller", null);
    pending.fail("connection failed");

    assertEquals(Status.Code.UNAVAILABLE, result.get(TIMEOUT_SECONDS, SECONDS).getCode());
    assertClientSpan(Status.Code.UNAVAILABLE, 1);
  }

  @Test
  void finishesWhenExecutorRejectsCloseCallback() throws Exception {
    Promise<GrpcClientRequest<Helloworld.Request, Helloworld.Response>> pending = Promise.promise();
    ClientCall<Helloworld.Request, Helloworld.Response> call =
        pendingChannel(pending)
            .newCall(
                GreeterGrpc.getSayHelloMethod(),
                CallOptions.DEFAULT.withExecutor(task -> {
                  throw new RejectedExecutionException("close callback rejected");
                }));
    CompletableFuture<Status> result = sendUnaryRequest(call);
    pending.fail("connection failed");

    assertClientSpan(Status.Code.UNKNOWN, 1);
    assertFalse(result.isDone());
  }

  @Test
  void propagatesTraceWhenMarshallerCannotReportItsMessageClass() throws Exception {
    MethodDescriptor<Helloworld.Request, Helloworld.Response> method =
        GreeterGrpc.getSayHelloMethod();
    MethodDescriptor.Marshaller<Helloworld.Request> protobuf = method.getRequestMarshaller();
    MethodDescriptor.PrototypeMarshaller<Helloworld.Request> requestMarshaller =
        new MethodDescriptor.PrototypeMarshaller<Helloworld.Request>() {
          @Override
          public Helloworld.Request getMessagePrototype() {
            return Helloworld.Request.getDefaultInstance();
          }

          @Override
          public Class<Helloworld.Request> getMessageClass() {
            throw new UnsupportedOperationException();
          }

          @Override
          public InputStream stream(Helloworld.Request request) {
            return protobuf.stream(request);
          }

          @Override
          public Helloworld.Request parse(InputStream stream) {
            return protobuf.parse(stream);
          }
        };
    GreeterGrpc.GreeterImplBase service =
        new GreeterGrpc.GreeterImplBase() {
          @Override
          public void sayHello(
              Helloworld.Request request, StreamObserver<Helloworld.Response> observer) {
            observer.onNext(Helloworld.Response.newBuilder().setMessage(request.getName()).build());
            observer.onCompleted();
          }
        };

    try (VertxGrpcClientTestServer server = new VertxGrpcClientTestServer(service, Runnable::run)) {
      ClientCall<Helloworld.Request, Helloworld.Response> call =
          server
              .getChannel()
              .newCall(
                  method.toBuilder().setRequestMarshaller(requestMarshaller).build(),
                  CallOptions.DEFAULT);
      assertEquals(Status.Code.OK, sendUnaryRequest(call).get(TIMEOUT_SECONDS, SECONDS).getCode());

      DDSpan clientSpan = assertClientSpan(Status.Code.OK, 2);
      DDSpan serverSpan =
          writer.stream()
              .flatMap(List::stream)
              .filter(span -> "grpc.server".contentEquals(span.getOperationName()))
              .findFirst()
              .orElseThrow(AssertionError::new);
      assertEquals(clientSpan.getTraceId(), serverSpan.getTraceId());
      assertEquals(clientSpan.getSpanId(), serverSpan.getParentId());
    }
  }

  private static Channel pendingChannel(
      Promise<GrpcClientRequest<Helloworld.Request, Helloworld.Response>> pending) {
    GrpcIoClient client =
        (GrpcIoClient)
            Proxy.newProxyInstance(
                GrpcIoClient.class.getClassLoader(),
                new Class<?>[] {GrpcIoClient.class},
                (proxy, method, args) -> {
                  assertEquals("request", method.getName());
                  return pending.future();
                });
    return new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(1, "localhost"));
  }

  private static ClientCall<Helloworld.Request, Helloworld.Response> newCall(Channel channel) {
    return channel.newCall(GreeterGrpc.getSayHelloMethod(), CallOptions.DEFAULT);
  }

  private static CompletableFuture<Status> sendUnaryRequest(
      ClientCall<Helloworld.Request, Helloworld.Response> call) {
    CompletableFuture<Status> result = new CompletableFuture<>();
    call.start(
        new ClientCall.Listener<Helloworld.Response>() {
          @Override
          public void onClose(Status status, Metadata trailers) {
            result.complete(status);
          }
        },
        new Metadata());
    call.request(2);
    call.sendMessage(Helloworld.Request.newBuilder().setName("world").build());
    call.halfClose();
    return result;
  }

  private static DDSpan assertClientSpan(Status.Code status, int expectedTraces) throws Exception {
    writer.waitForTraces(expectedTraces);
    tracer.flush();
    assertEquals(expectedTraces, writer.size());
    List<DDSpan> clientSpans =
        writer.stream()
            .flatMap(List::stream)
            .filter(span -> "grpc-client".equals(String.valueOf(span.getTag(Tags.COMPONENT))))
            .collect(Collectors.toList());
    assertEquals(1, clientSpans.size());
    DDSpan span = clientSpans.get(0);
    assertEquals("grpc.client", span.getOperationName().toString());
    assertEquals("example.Greeter/SayHello", span.getResourceName().toString());
    assertEquals(status.name(), span.getTag("grpc.status.code"));
    assertEquals(status.value(), span.getTag(GRPC_STATUS_CODE));
    assertEquals(status != Status.Code.OK, span.isError());
    return span;
  }
}
