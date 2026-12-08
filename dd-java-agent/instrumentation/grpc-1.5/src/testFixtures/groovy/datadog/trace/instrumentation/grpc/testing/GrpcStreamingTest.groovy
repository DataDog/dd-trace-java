package datadog.trace.instrumentation.grpc.testing

import com.google.common.util.concurrent.MoreExecutors
import datadog.context.Context
import datadog.trace.agent.test.naming.VersionedNamingTestBase
import datadog.trace.api.DDSpanTypes
import datadog.trace.bootstrap.instrumentation.api.InstrumentationTags
import datadog.trace.bootstrap.instrumentation.api.Tags
import example.GreeterGrpc
import example.Helloworld
import io.grpc.BindableService
import io.grpc.stub.StreamObserver

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

abstract class GrpcStreamingTest extends VersionedNamingTestBase {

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

  protected List<Boolean> directExecutorCases() {
    [true]
  }

  protected boolean hasClientMessageSpans() {
    false
  }

  @Override
  protected void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig("dd.trace.grpc.ignored.inbound.methods", "example.Greeter/IgnoreInbound")
    injectSysConfig("dd.trace.grpc.ignored.outbound.methods", "example.Greeter/Ignore")
    if (hasClientMessageSpans()) {
      injectSysConfig("integration.grpc-message.enabled", "true")
    }
    // here to trigger wrapping to record scheduling time - the logic is trivial so it's enough to verify
    // that ClassCastExceptions do not arise from the wrapping
    injectSysConfig("dd.profiling.enabled", "true")
  }

  def "test conversation #name"() {
    setup:

    def msgCount = serverMessageCount
    def serverReceived = new CopyOnWriteArrayList<>()
    def clientReceived = new CopyOnWriteArrayList<>()
    def error = new AtomicReference()

    BindableService greeter = new GreeterGrpc.GreeterImplBase() {
        @Override
        StreamObserver<Helloworld.Response> conversation(StreamObserver<Helloworld.Response> observer) {
          return new StreamObserver<Helloworld.Response>() {
              @Override
              void onNext(Helloworld.Response value) {

                serverReceived << value.message

                (1..msgCount).each {
                  if (Context.isCaptureEnabled()) {
                    observer.onNext(value)
                  } else {
                    observer.onError(new IllegalStateException("not capturing contexts!"))
                  }
                }
              }

              @Override
              void onError(Throwable t) {
                if (Context.isCaptureEnabled()) {
                  error.set(t)
                  observer.onError(t)
                } else {
                  observer.onError(new IllegalStateException("not capturing contexts!"))
                }
              }

              @Override
              void onCompleted() {
                if (Context.isCaptureEnabled()) {
                  observer.onCompleted()
                } else {
                  observer.onError(new IllegalStateException("not capturing contexts!"))
                }
              }
            }
        }
      }
    def executor = directExecutor ? MoreExecutors.directExecutor() : Executors.newCachedThreadPool()
    def server = startServer(greeter, executor)
    def client = GreeterGrpc.newStub(server.channel).withWaitForReady()

    when:
    def streamObserver = client.conversation(new StreamObserver<Helloworld.Response>() {
        @Override
        void onNext(Helloworld.Response value) {
          if (Context.isCaptureEnabled()) {
            clientReceived << value.message
          } else {
            error.set(new IllegalStateException("not capturing contexts!"))
          }
        }

        @Override
        void onError(Throwable t) {
          if (Context.isCaptureEnabled()) {
            error.set(t)
          } else {
            error.set(new IllegalStateException("not capturing contexts!"))
          }
        }

        @Override
        void onCompleted() {
          if (!Context.isCaptureEnabled()) {
            error.set(new IllegalStateException("not capturing contexts!"))
          }
        }
      })

    clientRange.each {
      def message = Helloworld.Response.newBuilder().setMessage("call $it").build()
      streamObserver.onNext(message)
    }
    streamObserver.onCompleted()

    then:
    error.get() == null
    TEST_WRITER.waitForTraces(2)
    error.get() == null
    serverReceived == clientRange.collect { "call $it" }
    clientReceived == serverRange.collect {
      clientRange.collect {
        "call $it"
      }
    }.flatten().sort()

    assertTraces(2) {
      trace((hasClientMessageSpans() ? clientMessageCount * serverMessageCount : 0) + 1) {
        span {
          operationName clientOperation()
          resourceName "example.Greeter/Conversation"
          spanType DDSpanTypes.RPC
          parent()
          errored false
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
            "request.type" "example.Helloworld\$Response"
            "response.type" "example.Helloworld\$Response"
            peerServiceFrom(Tags.RPC_SERVICE)
            defaultTags()
          }
        }
        if (hasClientMessageSpans()) {
          (1..(clientMessageCount * serverMessageCount)).each {
            span {
              operationName "grpc.message"
              resourceName "grpc.message"
              spanType DDSpanTypes.RPC
              childOf span(0)
              errored false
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
      trace(clientMessageCount + 1) {
        span {
          operationName serverOperation()
          resourceName "example.Greeter/Conversation"
          spanType DDSpanTypes.RPC
          childOf trace(0).get(0)
          errored false
          tags {
            "$Tags.COMPONENT" "grpc-server"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_SERVER
            "status.code" "OK"
            "grpc.status.code" "OK"
            "$InstrumentationTags.GRPC_STATUS_CODE" 0
            defaultTags(true)
          }
        }
        clientRange.each {
          span {
            operationName "grpc.message"
            resourceName "grpc.message"
            spanType DDSpanTypes.RPC
            childOf span(0)
            errored false
            tags {
              "$Tags.COMPONENT" "grpc-server"
              "$Tags.SPAN_KIND" Tags.SPAN_KIND_SERVER
              "message.type" "example.Helloworld\$Response"
              defaultTags()
            }
          }
        }
      }
    }

    cleanup:
    server?.close()
    if (executor instanceof ExecutorService) {
      executor.shutdownNow()
    }

    where:
    [name, clientMessageCount, serverMessageCount, directExecutor] << conversationCases()

    clientRange = 1..clientMessageCount
    serverRange = 1..serverMessageCount
  }

  private List<List<Object>> conversationCases() {
    directExecutorCases().collectMany { direct ->
      [["A", 1, 1], ["B", 2, 1], ["C", 1, 2], ["D", 2, 2], ["E", 3, 3]].collect { row ->
        row + direct
      }
    }
  }
}
