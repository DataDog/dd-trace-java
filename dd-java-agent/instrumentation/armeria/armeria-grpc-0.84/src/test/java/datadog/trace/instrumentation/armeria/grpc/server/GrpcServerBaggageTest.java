package datadog.trace.instrumentation.armeria.grpc.server;

import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static io.grpc.Metadata.ASCII_STRING_MARSHALLER;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.DDSpanId;
import datadog.trace.api.DDTraceId;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import example.GreeterGrpc;
import example.Helloworld.Request;
import example.Helloworld.Response;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import org.tabletest.junit.TableTest;

@WithConfig(key = TRACE_PROPAGATION_STYLE, value = "tracecontext,baggage")
class GrpcServerBaggageTest extends AbstractInstrumentationTest {
  private static final String TRACE_ID_HEX = "0000000000000000000000000000007b";
  private static final String PARENT_SPAN_ID_HEX = "00000000000001c8";

  @TableTest({
    "Scenario                  | failCallbacks | traceContext",
    "baggage only              | false         | false       ",
    "baggage only with failure | true          | false       ",
    "trace and baggage         | false         | true        ",
    "trace and baggage failure | true          | true        "
  })
  void callbacksRestoreFullContext(boolean failCallbacks, boolean traceContext) {
    CallbackFixture.check(failCallbacks, traceContext);
  }

  private static final class CallbackFixture implements ServerCallHandler<Request, Response> {
    private final String callback;
    private final boolean failCallbacks;
    private final boolean traceContext;
    private final Context unrelated;
    private final RuntimeException failure = new IllegalStateException("callback failed");
    private AgentSpan serverSpan;
    private ServerCall<Request, Response> wrappedCall;

    private CallbackFixture(
        String callback,
        boolean failCallbacks,
        boolean traceContext,
        Context unrelated
    ) {
      this.callback = callback;
      this.failCallbacks = failCallbacks;
      this.traceContext = traceContext;
      this.unrelated = unrelated;
    }

    static void check(boolean failCallbacks, boolean traceContext) {
      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("baggage", ASCII_STRING_MARSHALLER), "user.id=abc123");
      if (traceContext) {
        headers.put(
            Metadata.Key.of("traceparent", ASCII_STRING_MARSHALLER),
            "00-" + TRACE_ID_HEX + "-" + PARENT_SPAN_ID_HEX + "-01"
        );
      }
      AgentSpan unrelatedSpan = startSpan("test", "unrelated");
      Context unrelated =
          Context.root().with(unrelatedSpan).with(Baggage.create(singletonMap("other", "value")));
      try (ContextScope ignored = unrelated.attach()) {
        for (String callback :
            new String[] {"start", "message", "halfClose", "ready", "cancel", "complete", "close"}) {
          CallbackFixture fixture =
              new CallbackFixture(callback, failCallbacks, traceContext, unrelated);
          try {
            if (failCallbacks) {
              assertSame(
                  fixture.failure,
                  assertThrows(RuntimeException.class, () -> fixture.startAndInvoke(headers))
              );
            } else {
              fixture.startAndInvoke(headers);
            }
            assertSame(unrelated, Context.current());
          } finally {
            if (fixture.serverSpan != null) {
              fixture.serverSpan.finish();
            }
          }
        }
      } finally {
        unrelatedSpan.finish();
      }
    }

    private void startAndInvoke(Metadata headers) {
      ServerCall.Listener<Request> listener =
          TracingServerInterceptor.INSTANCE.interceptCall(new CheckingCall(), headers, this);
      assertSame(unrelated, Context.current());
      invokeCallback(listener);
    }

    @Override
    public ServerCall.Listener<Request> startCall(
        ServerCall<Request, Response> call,
        Metadata headers
    ) {
      wrappedCall = call;
      serverSpan = activeSpan();
      assertEquals(
          traceContext ? DDSpanId.fromHex(PARENT_SPAN_ID_HEX) : 0,
          ((DDSpan) serverSpan).getParentId()
      );
      if (callback.equals("start")) {
        checkContext();
      }
      return new CheckingListener();
    }

    private void checkContext() {
      assertEquals(
          singletonMap("user.id", "abc123"),
          Baggage.fromContext(Context.current()).asMap()
      );
      AgentSpan active = activeSpan();
      assertNotNull(active);
      assertEquals(
          traceContext ? DDTraceId.fromHex(TRACE_ID_HEX) : serverSpan.getTraceId(),
          active.getTraceId()
      );
      if (!callback.equals("message")) {
        assertSame(serverSpan, active);
      }
      if (failCallbacks) {
        throw failure;
      }
    }

    private void invokeCallback(ServerCall.Listener<Request> listener) {
      switch (callback) {
        case "start":
          break;
        case "message":
          listener.onMessage(Request.getDefaultInstance());
          break;
        case "halfClose":
          listener.onHalfClose();
          break;
        case "ready":
          listener.onReady();
          break;
        case "cancel":
          listener.onCancel();
          break;
        case "complete":
          listener.onComplete();
          break;
        case "close":
          wrappedCall.close(Status.OK, new Metadata());
          break;
        default:
          throw new AssertionError("Unknown callback: " + callback);
      }
    }

    private final class CheckingCall extends ServerCall<Request, Response> {
      @Override
      public void request(int count) {}

      @Override
      public void sendHeaders(Metadata metadata) {}

      @Override
      public void sendMessage(Response message) {}

      @Override
      public void close(Status status, Metadata trailers) {
        checkContext();
      }

      @Override
      public boolean isCancelled() {
        return false;
      }

      @Override
      public MethodDescriptor<Request, Response> getMethodDescriptor() {
        return GreeterGrpc.getSayHelloMethod();
      }
    }

    private final class CheckingListener extends ServerCall.Listener<Request> {
      @Override
      public void onMessage(Request request) {
        checkContext();
      }

      @Override
      public void onHalfClose() {
        checkContext();
      }

      @Override
      public void onReady() {
        checkContext();
      }

      @Override
      public void onCancel() {
        checkContext();
      }

      @Override
      public void onComplete() {
        checkContext();
      }
    }
  }
}
