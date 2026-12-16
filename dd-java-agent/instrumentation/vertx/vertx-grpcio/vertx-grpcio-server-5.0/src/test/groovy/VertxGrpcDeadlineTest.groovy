import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan

import datadog.trace.bootstrap.instrumentation.api.AgentSpan
import datadog.trace.instrumentation.grpc.testing.GrpcTestServer
import example.GreeterGrpc
import example.Helloworld
import io.grpc.BindableService
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.MethodDescriptor
import io.grpc.Status
import io.grpc.stub.ServerCallStreamObserver
import io.grpc.stub.StreamObserver
import io.vertx.core.Future
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.HttpClientOptions
import io.vertx.core.http.HttpMethod
import io.vertx.core.http.HttpVersion

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VertxGrpcDeadlineTest extends VertxGrpcTest {
  @Override
  protected GrpcTestServer startServer(BindableService service, Executor executor) {
    new VertxGrpcTestServer(service, new TestDeadlineInterceptor())
  }

  def "finishes the server span when the gRPC deadline expires"() {
    setup:
    def serviceStarted = new CountDownLatch(1)
    def serviceCancelled = new CountDownLatch(1)
    def handlerSpan = new AtomicReference<AgentSpan>()
    def heldResponse = new AtomicReference<StreamObserver<Helloworld.Response>>()
    def service = new GreeterGrpc.GreeterImplBase() {
        @Override
        void sayHello(Helloworld.Request request, StreamObserver<Helloworld.Response> observer) {
          ((ServerCallStreamObserver<Helloworld.Response>) observer).setOnCancelHandler(serviceCancelled.&countDown)
          heldResponse.set(observer)
          handlerSpan.set(activeSpan())
          serviceStarted.countDown()
        }
      }
    def server = new VertxGrpcTestServer(service)
    def client = server.vertx.createHttpClient(new HttpClientOptions()
      .setHttp2ClearTextUpgrade(false)
      .setProtocolVersion(HttpVersion.HTTP_2))

    when:
    def path = "/" + GreeterGrpc.sayHelloMethod.fullMethodName
    def httpRequest = client.request(HttpMethod.POST, server.port, "127.0.0.1", path).await(5, TimeUnit.SECONDS)
    httpRequest.putHeader("content-type", "application/grpc")
    // A raw HTTP/2 request lets the server own the deadline.
    httpRequest.putHeader("grpc-timeout", "1S")
    byte[] message = Helloworld.Request.newBuilder().setName("hold").build().toByteArray()
    def grpcStatus = httpRequest.send(Buffer.buffer().appendByte((byte) 0).appendInt(message.length).appendBytes(message))
      .compose { response ->
        assert response.statusCode() == 200
        def statusHeader = response.getHeader("grpc-status")
        if (statusHeader != null) {
          return Future.succeededFuture(statusHeader)
        }
        response.body().map { response.trailers().get("grpc-status") }
      }
      .await(5, TimeUnit.SECONDS)

    then:
    serviceStarted.await(5, TimeUnit.SECONDS)
    grpcStatus == "4"

    and:
    TEST_WRITER.waitForTracesMax(1, 5)
    TEST_WRITER.size() == 1
    def trace = TEST_WRITER[0]
    trace.size() == 2
    def serverSpan = trace.find { it.operationName.toString() == "grpc.server" }
    serverSpan.finished
    serverSpan.error
    serverSpan.getTag("grpc.status.code").toString() == "DEADLINE_EXCEEDED"
    serverSpan.getTag("rpc.grpc.status_code") == 4
    serverSpan.getTag("canceled") == null
    handlerSpan.get().spanId == serverSpan.spanId
    serviceCancelled.count == 1
    def errorTags = serverSpan.tags.findAll { key, value -> key.startsWith("error.") }

    when:
    try {
      heldResponse.get().onError(Status.CANCELLED.asRuntimeException())
    } catch (IllegalStateException ignored) {
      // Vert.x can reject the late response after the transport has closed.
    }

    then:
    serverSpan.getTag("grpc.status.code").toString() == "DEADLINE_EXCEEDED"
    serverSpan.getTag("rpc.grpc.status_code") == 4
    serverSpan.error
    serverSpan.tags.findAll { key, value -> key.startsWith("error.") } == errorTags

    cleanup:
    try {
      client?.close()?.await(5, TimeUnit.SECONDS)
    } finally {
      server?.close()
    }
  }
}

class VertxGrpcStreamingWithDeadlineTest extends VertxGrpcStreamingTest {
  @Override
  protected GrpcTestServer startServer(BindableService service, Executor executor) {
    new VertxGrpcTestServer(service, new TestDeadlineInterceptor())
  }
}

final class TestDeadlineInterceptor implements ClientInterceptor {
  @Override
  <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> method, CallOptions options, Channel next) {
    next.newCall(method, options.withDeadlineAfter(30, TimeUnit.SECONDS))
  }
}
