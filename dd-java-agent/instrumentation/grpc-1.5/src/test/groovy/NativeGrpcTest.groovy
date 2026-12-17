import com.google.common.util.concurrent.MoreExecutors
import datadog.context.Context
import datadog.trace.bootstrap.instrumentation.api.Baggage
import datadog.trace.api.DDSpanTypes
import datadog.trace.api.DDTags
import datadog.trace.bootstrap.instrumentation.api.AgentPropagation
import datadog.trace.bootstrap.instrumentation.api.InstrumentationTags
import datadog.trace.bootstrap.instrumentation.api.Tags
import datadog.trace.instrumentation.grpc.server.GrpcExtractAdapter
import datadog.trace.instrumentation.grpc.testing.GrpcTest
import datadog.trace.instrumentation.grpc.testing.GrpcTestServer
import example.GreeterGrpc
import example.Helloworld
import io.grpc.BindableService
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.stub.MetadataUtils
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.NettyServerBuilder
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.StreamObserver

import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

abstract class NativeGrpcTest extends GrpcTest {
  private static final long SHUTDOWN_TIMEOUT_SECONDS = 10
  private static final Metadata.Key<String> BAGGAGE_HEADER =
  Metadata.Key.of("baggage", Metadata.ASCII_STRING_MARSHALLER)

  def "test inbound baggage is current in the handler and propagated downstream"() {
    setup:
    def handlerBaggage = new AtomicReference<Map<String, String>>()
    def downstreamBaggage = new AtomicReference<String>()
    def downstreamClient = new AtomicReference<GreeterGrpc.GreeterBlockingStub>()
    BindableService greeter = new GreeterGrpc.GreeterImplBase() {
        @Override
        void sayHello(
          final Helloworld.Request req, final StreamObserver<Helloworld.Response> responseObserver) {
          handlerBaggage.set(Baggage.fromContext(Context.current())?.asMap())
          // outbound call made from the handler, which should carry the inbound baggage
          def downstream = downstreamClient.get().ignoreInbound(req)
          responseObserver.onNext(Helloworld.Response.newBuilder().setMessage(downstream.message).build())
          responseObserver.onCompleted()
        }

        @Override
        void ignoreInbound(
          final Helloworld.Request req, final StreamObserver<Helloworld.Response> responseObserver) {
          responseObserver.onNext(Helloworld.Response.newBuilder().setMessage("Hello $req.name").build())
          responseObserver.onCompleted()
        }
      }
    def captureDownstreamBaggage = new ServerInterceptor() {
        @Override
        <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
          if (call.methodDescriptor.fullMethodName == "example.Greeter/IgnoreInbound") {
            downstreamBaggage.set(headers.get(BAGGAGE_HEADER))
          }
          return next.startCall(call, headers)
        }
      }
    // no directExecutor: the handler blocks on its downstream call to the same server
    Server server = InProcessServerBuilder.forName(getClass().name)
      .addService(ServerInterceptors.intercept(greeter, captureDownstreamBaggage)).build().start()
    ManagedChannel channel = InProcessChannelBuilder.forName(getClass().name).build()
    downstreamClient.set(GreeterGrpc.newBlockingStub(channel))
    def inbound = new Metadata()
    inbound.put(BAGGAGE_HEADER, "user.id=abc123,jtbd=checkout")
    GreeterGrpc.GreeterBlockingStub client = GreeterGrpc.newBlockingStub(channel)
      .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(inbound))

    when:
    def response = client.sayHello(Helloworld.Request.newBuilder().setName("whatever").build())
    TEST_WRITER.waitForTraces(2)

    then:
    response.message == "Hello whatever"
    handlerBaggage.get() == ["user.id": "abc123", "jtbd": "checkout"]
    downstreamBaggage.get()?.split(",") as Set == ["user.id=abc123", "jtbd=checkout"] as Set

    cleanup:
    channel?.shutdownNow()?.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    server?.shutdownNow()?.awaitTermination()
  }

  @Override
  protected GrpcTestServer startServer(BindableService service, Executor executor) {
    NativeGrpcTestServer.inProcess(service, executor)
  }

  @Override
  protected GrpcTestServer startRequestResponseServer(BindableService service, Executor executor, boolean repeatBuild) {
    NativeGrpcTestServer.netty(service, executor, repeatBuild)
  }

  @Override
  protected List<List<Object>> requestResponseCases() {
    [false, true].collectMany { repeatBuild ->
      ["some name", "some other name"].collectMany { name ->
        [
          [name, MoreExecutors.directExecutor(), repeatBuild],
          [
            name,
            new ForkJoinPool(Runtime.runtime.availableProcessors(), ForkJoinPool.defaultForkJoinWorkerThreadFactory, null, true),
            repeatBuild
          ],
          [name, Executors.newSingleThreadExecutor(), repeatBuild]
        ]
      }
    }
  }

  def "test error thrown - #name"() {
    setup:

    def error = status.asRuntimeException()
    BindableService greeter = new GreeterGrpc.GreeterImplBase() {
        @Override
        void sayHello(
          final Helloworld.Request req, final StreamObserver<Helloworld.Response> responseObserver) {
          throw error
        }
      }
    def server = NativeGrpcTestServer.netty(greeter, MoreExecutors.directExecutor())
    def client = GreeterGrpc.newBlockingStub(server.channel)

    when:
    client.sayHello(Helloworld.Request.newBuilder().setName(name).build())
    // wait here to make checkpoint asserts deterministic
    TEST_WRITER.waitForTraces(2)

    then:
    thrown StatusRuntimeException

    assertTraces(2) {
      trace(1) {
        span {
          operationName clientOperation()
          resourceName "example.Greeter/SayHello"
          spanType DDSpanTypes.RPC
          parent()
          errored true
          measured true
          tags {
            "$Tags.COMPONENT" "grpc-client"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
            "$Tags.RPC_SERVICE" "example.Greeter"
            "$Tags.PEER_HOSTNAME" "localhost"
            "$Tags.PEER_HOST_IPV4" "127.0.0.1"
            "$Tags.PEER_PORT" server.port
            "status.code" "UNKNOWN"
            "grpc.status.code" "UNKNOWN"
            "$InstrumentationTags.GRPC_STATUS_CODE" 2
            "request.type" "example.Helloworld\$Request"
            "response.type" "example.Helloworld\$Response"
            "status.description" { it == null || String}
            if (this.isDataStreamsEnabled()) {
              "$DDTags.PATHWAY_HASH" String
            }
            peerServiceFrom(Tags.RPC_SERVICE)
            defaultTags()
          }
        }
      }
      trace(2) {
        span {
          operationName serverOperation()
          resourceName "example.Greeter/SayHello"
          spanType DDSpanTypes.RPC
          childOf trace(0).get(0)
          errored errorFlag
          measured true
          tags {
            "$Tags.COMPONENT" "grpc-server"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_SERVER
            "status.code" "${status.code.name()}"
            "grpc.status.code" "${status.code.name()}"
            "$InstrumentationTags.GRPC_STATUS_CODE" status.code.value()
            "status.description"  { it == null || String}
            errorTags error.class, error.message
            if (this.isDataStreamsEnabled()) {
              "$DDTags.PATHWAY_HASH" String
            }
            defaultTags(true)
          }
        }
        span {
          operationName "grpc.message"
          resourceName "grpc.message"
          spanType DDSpanTypes.RPC
          childOf span(0)
          errored false
          measured true
          tags {
            "$Tags.COMPONENT" "grpc-server"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_SERVER
            "message.type" "example.Helloworld\$Request"
            defaultTags()
          }
        }
      }
    }

    cleanup:
    server?.close()

    where:
    name                                    | status                                                                  | errorFlag
    "Runtime - cause"                       | Status.UNKNOWN.withCause(new RuntimeException("some error"))            | true
    "Status - cause"                        | Status.PERMISSION_DENIED.withCause(new RuntimeException("some error"))  | true
    "StatusRuntime - cause"                 | Status.UNIMPLEMENTED.withCause(new RuntimeException("some error"))      | true
    "Runtime - description"                 | Status.UNKNOWN.withDescription("some description")                      | true
    "Status - description"                  | Status.PERMISSION_DENIED.withDescription("some description")            | true
    "StatusRuntime - description"           | Status.UNIMPLEMENTED.withDescription("some description")                | true
    "StatusRuntime - Not errored no cause"   | Status.fromCodeValue(15).withDescription("some description")           | false
    "StatusRuntime - Not errored with cause" | Status.fromCodeValue(15).withCause(new RuntimeException("some error")) | false
  }

  def "skip binary headers"() {
    setup:
    def meta = new Metadata()
    meta.put(Metadata.Key.<String> of("test", Metadata.ASCII_STRING_MARSHALLER), "val")
    meta.put(Metadata.Key.<byte[]> of("test-bin", Metadata.BINARY_BYTE_MARSHALLER), "bin-val".bytes)

    when:
    def keys = new ArrayList()
    GrpcExtractAdapter.GETTER.forEachKey(meta, new AgentPropagation.KeyClassifier() {

        @Override
        boolean accept(String key, String value) {
          keys.add(key.toLowerCase())
          return true
        }
      })

    then:
    keys == ["test"]
  }
}

abstract class GrpcDataStreamsEnabledForkedTest extends NativeGrpcTest {
  @Override
  protected boolean isDataStreamsEnabled() {
    return true
  }
}

class GrpcDataStreamsEnabledV0Test extends GrpcDataStreamsEnabledForkedTest {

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

class GrpcDataStreamsEnabledV1ForkedTest extends GrpcDataStreamsEnabledForkedTest {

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

class GrpcDataStreamsDisabledForkedTest extends NativeGrpcTest {
  @Override
  protected boolean isDataStreamsEnabled() {
    return false
  }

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

class GrpcClientMessagesEnabledTest extends GrpcDataStreamsEnabledV0Test {
  @Override
  protected boolean hasClientMessageSpans() {
    true
  }
}

final class NativeGrpcTestServer implements GrpcTestServer {
  private final Server server
  final ManagedChannel channel

  private NativeGrpcTestServer(Server server, ManagedChannel channel) {
    this.server = server
    this.channel = channel
  }

  static GrpcTestServer netty(BindableService service, Executor executor, boolean repeatBuild = false) {
    def builder = NettyServerBuilder.forPort(0).addService(service).executor(executor)
    if (repeatBuild) {
      builder.build()
    }
    def server = builder.build().start()
    new NativeGrpcTestServer(server, NettyChannelBuilder.forAddress("localhost", server.port).usePlaintext().build())
  }

  static GrpcTestServer inProcess(BindableService service, Executor executor) {
    def name = InProcessServerBuilder.generateName()
    def server = InProcessServerBuilder.forName(name).addService(service).executor(executor).build().start()
    new NativeGrpcTestServer(server, InProcessChannelBuilder.forName(name).build())
  }

  @Override
  int getPort() {
    server.port
  }

  @Override
  void close() {
    try {
      channel.shutdownNow().awaitTermination(10, TimeUnit.SECONDS)
    } finally {
      server.shutdownNow().awaitTermination(10, TimeUnit.SECONDS)
    }
  }
}
