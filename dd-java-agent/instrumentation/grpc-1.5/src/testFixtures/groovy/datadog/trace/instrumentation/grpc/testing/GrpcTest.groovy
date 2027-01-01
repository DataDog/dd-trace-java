package datadog.trace.instrumentation.grpc.testing

import static datadog.trace.agent.test.asserts.TagsAssert.codeOriginTags
import static datadog.trace.api.config.TraceInstrumentationConfig.GRPC_SERVER_ERROR_STATUSES

import com.google.common.util.concurrent.MoreExecutors
import datadog.appsec.api.blocking.BlockingContentType
import datadog.appsec.api.blocking.BlockingException
import datadog.appsec.api.login.EventTrackerService
import datadog.appsec.api.login.EventTrackerV2
import datadog.appsec.api.user.User
import datadog.appsec.api.user.UserService
import datadog.trace.agent.test.naming.VersionedNamingTestBase
import datadog.trace.api.DDSpanId
import datadog.trace.api.DDSpanTypes
import datadog.trace.api.DDTags
import datadog.trace.api.GlobalTracer
import datadog.trace.api.appsec.AppSecContext
import datadog.trace.api.appsec.AppSecEventTracker
import datadog.trace.api.function.TriConsumer
import datadog.trace.api.function.TriFunction
import datadog.trace.api.gateway.Flow
import datadog.trace.api.gateway.RequestContext
import datadog.trace.api.gateway.RequestContextSlot
import datadog.trace.bootstrap.instrumentation.api.AgentTracer
import datadog.trace.bootstrap.instrumentation.api.InstrumentationTags
import datadog.trace.bootstrap.instrumentation.api.Tags
import datadog.trace.core.datastreams.StatsGroup
import example.GreeterGrpc
import example.Helloworld
import io.grpc.BindableService
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.StreamObserver
import spock.lang.Requires
import spock.lang.Shared

import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.BiFunction
import java.util.function.Function
import java.util.function.Supplier

import static datadog.trace.agent.test.utils.TraceUtils.basicSpan
import static datadog.trace.agent.test.utils.TraceUtils.runUnderTrace
import static datadog.trace.api.gateway.Events.EVENTS
import static java.util.Collections.synchronizedList

abstract class GrpcTest extends VersionedNamingTestBase {

  @Shared
  def ig

  def collectedAppSecHeaders = [:]
  boolean appSecHeaderDone = false
  def collectedAppSecReqMsgs = []
  def collectedAppSecServerMethods = []
  final RecordingAppSecContext appSecContext = new RecordingAppSecContext()
  /** Names of the AppSec callbacks that returned a Flow, in call order. */
  final List<String> firedAppSecEvents = synchronizedList([])
  /** Flow returned by each AppSec callback, keyed by event name; absent events return an empty Flow. */
  volatile Map<String, Flow<Void>> appSecFlows = [:]

  @Override
  final String service() {
    return null
  }

  @Override
  final String operation() {
    return null
  }

  protected abstract String clientOperation()

  protected abstract String serverOperation()

  protected abstract GrpcTestServer startServer(BindableService service, Executor executor)

  protected GrpcTestServer startRequestResponseServer(BindableService service, Executor executor, boolean repeatBuild) {
    startServer(service, executor)
  }

  protected List<List<Object>> requestResponseCases() {
    [["some name", MoreExecutors.directExecutor(), false]]
  }

  protected boolean hasClientMessageSpans() {
    false
  }

  /** Whether the server side runs the grpc-1.5 server interceptor, so AppSec block failures are reported. */
  protected boolean testAppSecBlockFailure() {
    true
  }

  @Override
  protected void configurePreAgent() {
    super.configurePreAgent()
    codeOriginSetup()
    injectSysConfig("dd.trace.grpc.ignored.inbound.methods", "example.Greeter/IgnoreInbound")
    injectSysConfig("dd.trace.grpc.ignored.outbound.methods", "example.Greeter/Ignore")
    if (hasClientMessageSpans()) {
      injectSysConfig("integration.grpc-message.enabled", "true")
    }
    // here to trigger wrapping to record scheduling time - the logic is trivial so it's enough to verify
    // that ClassCastExceptions do not arise from the wrapping
    injectSysConfig("dd.profiling.enabled", "true")
    injectSysConfig(GRPC_SERVER_ERROR_STATUSES, "2-14", true)
  }

  def setupSpec() {
    ig = AgentTracer.get().getCallbackProvider(RequestContextSlot.APPSEC)
  }

  protected Flow<Void> appSecFlow(String event) {
    firedAppSecEvents << event
    appSecFlows.getOrDefault(event, Flow.ResultFlow.empty())
  }

  def setup() {
    ig.registerCallback(EVENTS.requestStarted(), { -> new Flow.ResultFlow(appSecContext) } as Supplier<Flow>)
    ig.registerCallback(EVENTS.requestClientSocketAddress(), { reqCtx, ip, port ->
      appSecFlow('requestClientSocketAddress')
    } as TriFunction<RequestContext, String, Integer, Flow<Void>>)
    ig.registerCallback(EVENTS.requestHeader(), { reqCtx, name, value ->
      collectedAppSecHeaders[name] = value
    } as TriConsumer<RequestContext, String, String>)
    ig.registerCallback(EVENTS.requestHeaderDone(), {
      appSecHeaderDone = true
      appSecFlow('requestHeaderDone')
    } as Function<RequestContext, Flow<Void>>)
    ig.registerCallback(EVENTS.grpcServerRequestMessage(), { reqCtx, obj ->
      collectedAppSecReqMsgs << obj
      appSecFlow('grpcServerRequestMessage')
    } as BiFunction<RequestContext, Object, Flow<Void>>)
    ig.registerCallback(EVENTS.grpcServerMethod(), { reqCtx, method ->
      collectedAppSecServerMethods << method
      appSecFlow('grpcServerMethod')
    } as BiFunction<RequestContext, String, Flow<Void>>)
  }

  def cleanup() {
    ig.reset()
  }

  def "test request-response #name #executor.class.simpleName"() {
    setup:

    ExecutorService responseExecutor = Executors.newSingleThreadExecutor()
    BindableService greeter = new GreeterGrpc.GreeterImplBase() {
        @Override
        void sayHello(
          final Helloworld.Request req, final StreamObserver<Helloworld.Response> responseObserver) {
          final Helloworld.Response reply = Helloworld.Response.newBuilder().setMessage("Hello $req.name").build()
          responseExecutor.execute {
            if (TEST_TRACER.activeSpan() == null) {
              responseObserver.onError(new IllegalStateException("no active span"))
            } else {
              responseObserver.onNext(reply)
              responseObserver.onCompleted()
            }
          }
        }
      }
    def server = startRequestResponseServer(greeter, executor, repeatBuild)
    def client = GreeterGrpc.newBlockingStub(server.channel)

    when:
    def response = runUnderTrace("parent") {
      def resp = client.sayHello(Helloworld.Request.newBuilder().setName(name).build())
      return resp
    }
    // wait here to make checkpoint asserts deterministic
    TEST_WRITER.waitForTraces(2)
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(2)
    }

    then:
    response.message == "Hello $name"
    codeOriginTags(TEST_WRITER)
    assertTraces(2) {
      trace(hasClientMessageSpans() ? 3 : 2) {
        basicSpan(it, "parent")
        span {
          operationName clientOperation()
          resourceName "example.Greeter/SayHello"
          spanType DDSpanTypes.RPC
          childOf span(0)
          errored false
          measured true
          tags {
            "$Tags.COMPONENT" "grpc-client"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
            "$Tags.RPC_SERVICE" "example.Greeter"
            "$Tags.PEER_HOSTNAME" "localhost"
            "$Tags.PEER_HOST_IPV4" "127.0.0.1"
            "$Tags.PEER_PORT" server.port
            "status.code" "OK"
            "grpc.status.code" "OK"
            "$InstrumentationTags.GRPC_STATUS_CODE" 0
            "request.type" "example.Helloworld\$Request"
            "response.type" "example.Helloworld\$Response"
            if (this.isDataStreamsEnabled()) {
              "$DDTags.PATHWAY_HASH" String
            }
            peerServiceFrom(Tags.RPC_SERVICE)
            defaultTags()
          }
        }
        if (hasClientMessageSpans()) {
          span {
            operationName "grpc.message"
            resourceName "grpc.message"
            spanType DDSpanTypes.RPC
            childOf span(1)
            errored false
            measured true
            tags {
              "$Tags.COMPONENT" "grpc-client"
              "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
              "message.type" "example.Helloworld\$Response"
              defaultTagsNoPeerService()
            }
          }
        }
      }
      trace(2) {
        span {
          operationName serverOperation()
          resourceName "example.Greeter/SayHello"
          spanType DDSpanTypes.RPC
          childOf trace(0).get(1)
          errored false
          measured true
          tags {
            "$Tags.COMPONENT" "grpc-server"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_SERVER
            "status.code" "OK"
            "grpc.status.code" "OK"
            "$InstrumentationTags.GRPC_STATUS_CODE" 0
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

    and:
    def traceId = TEST_WRITER[0].traceId.first()
    traceId.toLong() as String == collectedAppSecHeaders['x-datadog-trace-id']
    collectedAppSecReqMsgs.size() == 1
    collectedAppSecReqMsgs.first().name == name
    collectedAppSecServerMethods.size() == 1
    collectedAppSecServerMethods.first() == 'example.Greeter/SayHello'
    appSecContext.blockFailures.get() == 0

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.groups.find { it.parentHash == 0 }
      verifyAll(first) {
        tags.hasAllTags("direction:out", "type:grpc")
      }

      StatsGroup second = TEST_DATA_STREAMS_WRITER.groups.find { it.parentHash == first.hash }
      verifyAll(second) {
        tags.hasAllTags("direction:in", "type:grpc")
      }
    }

    cleanup:
    server?.close()
    responseExecutor?.shutdownNow()
    if (executor instanceof ExecutorService) {
      (executor as ExecutorService).shutdownNow()
    }

    where:
    [name, executor, repeatBuild] << requestResponseCases()
  }

  @Requires({ instance.testAppSecBlockFailure() })
  def "test AppSec #flow.class.simpleName on #event is reported as #expectedBlockFailures block failures"() {
    setup:
    appSecFlows = [(event): flow]
    def receivedNames = synchronizedList([])
    BindableService greeter = new GreeterGrpc.GreeterImplBase() {
        @Override
        void sayHello(
          final Helloworld.Request req, final StreamObserver<Helloworld.Response> responseObserver) {
          receivedNames << req.name
          responseObserver.onNext(Helloworld.Response.newBuilder().setMessage("Hello $req.name").build())
          responseObserver.onCompleted()
        }
      }
    // request-response server: a network transport, so the client socket address callback fires
    def server = startRequestResponseServer(greeter, MoreExecutors.directExecutor(), false)
    def client = GreeterGrpc.newBlockingStub(server.channel)

    when:
    def response = client.sayHello(Helloworld.Request.newBuilder().setName("attack").build())
    TEST_WRITER.waitForTraces(2)

    then: 'gRPC is monitoring-only: the message still reaches the service'
    response.message == "Hello attack"
    receivedNames == ["attack"]
    collectedAppSecReqMsgs.size() == 1
    firedAppSecEvents.count { it == event } == 1

    and: 'only a blocking action is reported, once, as a block failure'
    appSecContext.blockFailures.get() == expectedBlockFailures

    cleanup:
    server?.close()

    where:
    event                        | flow                   | expectedBlockFailures
    'requestClientSocketAddress' | new BlockingFlow()     | 1
    'requestHeaderDone'          | new BlockingFlow()     | 1
    'grpcServerMethod'           | new BlockingFlow()     | 1
    'grpcServerRequestMessage'   | new BlockingFlow()     | 1
    'grpcServerRequestMessage'   | new NonBlockingFlow()  | 0
  }

  @Requires({ instance.testAppSecBlockFailure() })
  def "test AppSec #flow.class.simpleName on SDK user is reported as #expectedBlockFailures block failures"() {
    setup:
    def previousEventTracker = GlobalTracer.getEventTracker()
    AppSecEventTracker.install()
    def receivedUserIds = synchronizedList([])
    ig.registerCallback(EVENTS.user(), { reqCtx, userId ->
      receivedUserIds << userId
      flow
    } as BiFunction<RequestContext, String, Flow<Void>>)
    def greeter = new SetUserGreeter()
    def server = startRequestResponseServer(greeter, MoreExecutors.directExecutor(), false)
    def client = GreeterGrpc.newBlockingStub(server.channel)

    when:
    def response = client.sayHello(Helloworld.Request.newBuilder().setName("attack").build())
    TEST_WRITER.waitForTraces(2)

    then: 'the SDK aborts the handler only on a blocking action, and the handler can still reply'
    response.message == "Hello attack"
    receivedUserIds == ["u"]
    greeter.blockingExceptions.size() == expectedBlockFailures

    and: 'only a blocking action is reported, once, as a block failure'
    appSecContext.blockFailures.get() == expectedBlockFailures

    cleanup:
    server?.close()
    GlobalTracer.setEventTracker(previousEventTracker)
    EventTrackerV2.setEventTrackerService(EventTrackerService.NO_OP)
    User.setUserService(UserService.NO_OP)

    where:
    flow                  | expectedBlockFailures
    new BlockingFlow()    | 1
    new NonBlockingFlow() | 0
  }

  def "test error - #name"() {
    setup:
    def error = status.asException()
    BindableService greeter = new GreeterGrpc.GreeterImplBase() {
        @Override
        void sayHello(
          final Helloworld.Request req, final StreamObserver<Helloworld.Response> responseObserver) {
          responseObserver.onError(error)
        }
      }
    def server = startServer(greeter, MoreExecutors.directExecutor())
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
            if (server.port > 0) {
              "$Tags.PEER_HOSTNAME" "localhost"
              "$Tags.PEER_HOST_IPV4" "127.0.0.1"
              "$Tags.PEER_PORT" server.port
            }
            "status.code" "${status.code.name()}"
            "grpc.status.code" "${status.code.name()}"
            "$InstrumentationTags.GRPC_STATUS_CODE" status.code.value()
            "status.description" description
            "request.type" "example.Helloworld\$Request"
            "response.type" "example.Helloworld\$Response"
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
          errored true
          measured true
          tags {
            "$Tags.COMPONENT" "grpc-server"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_SERVER
            "status.code" "${status.code.name()}"
            "grpc.status.code" "${status.code.name()}"
            "$InstrumentationTags.GRPC_STATUS_CODE" status.code.value()
            "status.description" description
            if (status.cause != null) {
              errorTags status.cause.class, status.cause.message
            }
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
    name                          | status                                                                 | description
    "Runtime - cause"             | Status.UNKNOWN.withCause(new RuntimeException("some error"))           | null
    "Status - cause"              | Status.PERMISSION_DENIED.withCause(new RuntimeException("some error")) | null
    "StatusRuntime - cause"       | Status.UNIMPLEMENTED.withCause(new RuntimeException("some error"))     | null
    "Runtime - description"       | Status.UNKNOWN.withDescription("some description")                     | "some description"
    "Status - description"        | Status.PERMISSION_DENIED.withDescription("some description")           | "some description"
    "StatusRuntime - description" | Status.UNIMPLEMENTED.withDescription("some description")               | "some description"
  }

  def "test ignore ignored methods"() {
    setup:

    ExecutorService responseExecutor = Executors.newSingleThreadExecutor()
    BindableService greeter = new GreeterGrpc.GreeterImplBase() {
        @Override
        void ignore(
          final Helloworld.Request req, final StreamObserver<Helloworld.Response> responseObserver) {
          final Helloworld.Response reply = Helloworld.Response.newBuilder().setMessage("Hello $req.name").build()
          responseExecutor.execute {
            responseObserver.onNext(reply)
            responseObserver.onCompleted()
          }
        }
      }
    def server = startServer(greeter, MoreExecutors.directExecutor())
    def client = GreeterGrpc.newBlockingStub(server.channel)

    when:
    def response = runUnderTrace("parent") {
      def resp = client.ignore(Helloworld.Request.newBuilder().setName("whatever").build())
      return resp
    }

    then:
    response.message == "Hello whatever"
    assertTraces(2) {
      trace(1) {
        basicSpan(it, "parent")
      }
      trace(2) {
        span {
          operationName serverOperation()
          resourceName "example.Greeter/Ignore"
          spanType DDSpanTypes.RPC
          parentSpanId DDSpanId.ZERO
          errored false
          measured true
          tags {
            "$Tags.COMPONENT" "grpc-server"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_SERVER
            "status.code" "OK"
            "grpc.status.code" "OK"
            "$InstrumentationTags.GRPC_STATUS_CODE" 0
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
    responseExecutor?.shutdownNow()
  }

  def "test ignore ignored inbound methods"() {
    setup:

    ExecutorService responseExecutor = Executors.newSingleThreadExecutor()
    BindableService greeter = new GreeterGrpc.GreeterImplBase() {
        @Override
        void ignoreInbound(
          final Helloworld.Request req, final StreamObserver<Helloworld.Response> responseObserver) {
          final Helloworld.Response reply = Helloworld.Response.newBuilder().setMessage("Hello $req.name").build()
          responseExecutor.execute {
            responseObserver.onNext(reply)
            responseObserver.onCompleted()
          }
        }
      }
    def server = startServer(greeter, MoreExecutors.directExecutor())
    def client = GreeterGrpc.newBlockingStub(server.channel)

    when:
    def response = client.ignoreInbound(Helloworld.Request.newBuilder().setName("whatever").build())

    then:
    response.message == "Hello whatever"
    assertTraces(1) {
      trace(hasClientMessageSpans() ? 2 : 1) {
        span {
          operationName clientOperation()
          resourceName "example.Greeter/IgnoreInbound"
          spanType DDSpanTypes.RPC
          parent()
          errored false
          measured true
          tags {
            "$Tags.COMPONENT" "grpc-client"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
            "$Tags.RPC_SERVICE" "example.Greeter"
            if (server.port > 0) {
              "$Tags.PEER_HOSTNAME" "localhost"
              "$Tags.PEER_HOST_IPV4" "127.0.0.1"
              "$Tags.PEER_PORT" server.port
            }
            "status.code" "OK"
            "grpc.status.code" "OK"
            "$InstrumentationTags.GRPC_STATUS_CODE" 0
            "request.type" "example.Helloworld\$Request"
            "response.type" "example.Helloworld\$Response"
            if (this.isDataStreamsEnabled()) {
              "$DDTags.PATHWAY_HASH" String
            }
            peerServiceFrom(Tags.RPC_SERVICE)
            defaultTags()
          }
        }
        if (hasClientMessageSpans()) {
          span {
            operationName "grpc.message"
            resourceName "grpc.message"
            spanType DDSpanTypes.RPC
            childOf span(0)
            errored false
            measured true
            tags {
              "$Tags.COMPONENT" "grpc-client"
              "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
              "message.type" "example.Helloworld\$Response"
              defaultTagsNoPeerService()
            }
          }
        }
      }
    }

    cleanup:
    server?.close()
    responseExecutor?.shutdownNow()
  }

  /** Service that identifies the user through the SDK and replies even if the SDK blocks. */
  static class SetUserGreeter extends GreeterGrpc.GreeterImplBase {
    final List<BlockingException> blockingExceptions = synchronizedList([])

    @Override
    void sayHello(
      final Helloworld.Request req, final StreamObserver<Helloworld.Response> responseObserver) {
      try {
        User.setUser("u", [:])
      } catch (BlockingException e) {
        blockingExceptions << e
      }
      responseObserver.onNext(Helloworld.Response.newBuilder().setMessage("Hello $req.name").build())
      responseObserver.onCompleted()
    }
  }

  /** AppSec request context stub that records block failure reports. */
  static class RecordingAppSecContext implements AppSecContext {
    final AtomicInteger blockFailures = new AtomicInteger()

    @Override
    boolean isManuallyKept() {
      false
    }

    @Override
    void reportBlockFailure() {
      blockFailures.incrementAndGet()
    }
  }

  /** Flow whose action asks to block the request. */
  static class BlockingFlow implements Flow<Void> {
    @Override
    Flow.Action getAction() {
      new Flow.Action.RequestBlockingAction(403, BlockingContentType.AUTO)
    }

    @Override
    Void getResult() {
      null
    }
  }

  /** Flow with a non-null action that does not ask to block the request. */
  static class NonBlockingFlow implements Flow<Void> {
    @Override
    Flow.Action getAction() {
      Flow.Action.Noop.INSTANCE
    }

    @Override
    Void getResult() {
      null
    }
  }
}
