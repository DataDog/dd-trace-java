package datadog.trace.instrumentation.grpc;

import static datadog.trace.api.config.TraceInstrumentationConfig.GRPC_IGNORED_OUTBOUND_METHODS;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE;
import static io.grpc.Metadata.ASCII_STRING_MARSHALLER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.instrumentation.grpc.client.ClientCallImplInstrumentation;
import datadog.trace.test.junit.utils.config.WithConfig;
import example.GreeterGrpc;
import example.Helloworld.Request;
import example.Helloworld.Response;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@WithConfig(key = TRACE_PROPAGATION_STYLE, value = "tracecontext,baggage")
@WithConfig(key = GRPC_IGNORED_OUTBOUND_METHODS, value = "example.Greeter/Ignore")
class GrpcBaggagePropagationTest extends AbstractInstrumentationTest {
  private static final Metadata.Key<String> BAGGAGE =
      Metadata.Key.of("baggage", ASCII_STRING_MARSHALLER);
  private static final long RESPONSE_TIMEOUT_SECONDS = 10;
  private static final long SHUTDOWN_TIMEOUT_SECONDS = 10;
  private static final String HEADER = "user.id=abc%20123,tenant=acme";
  private final AtomicReference<String> receivedHeader = new AtomicReference<>();
  private final AtomicReference<Baggage> startCallBaggage = new AtomicReference<>();
  private final AtomicReference<Baggage> completedBaggage = new AtomicReference<>();
  private Server server;
  private ManagedChannel channel;
  private GreeterGrpc.GreeterStub client;

  @BeforeEach
  void startServer() throws Exception {
    ServerServiceDefinition service =
        ServerInterceptors.intercept(
            new GreeterGrpc.GreeterImplBase() {
              @Override
              public void sayHello(Request request, StreamObserver<Response> observer) {
                if (request.getName().equals("relay")) {
                  client.sayHello(Request.newBuilder().setName("downstream").build(), observer);
                } else {
                  observer.onNext(Response.newBuilder().setMessage(currentUser()).build());
                  observer.onCompleted();
                }
              }

              @Override
              public void ignore(Request request, StreamObserver<Response> observer) {
                observer.onNext(Response.newBuilder().setMessage(currentUser()).build());
                observer.onCompleted();
              }

              @Override
              public StreamObserver<Response> conversation(StreamObserver<Response> observer) {
                return new StreamObserver<Response>() {
                  @Override
                  public void onNext(Response message) {
                    observer.onNext(
                        Response.newBuilder()
                            .setMessage(currentUser() + ":" + message.getMessage())
                            .build());
                  }

                  @Override
                  public void onError(Throwable error) {
                    observer.onError(error);
                  }

                  @Override
                  public void onCompleted() {
                    completedBaggage.set(Baggage.fromContext(Context.current()));
                    observer.onCompleted();
                  }
                };
              }
            },
            new io.grpc.ServerInterceptor() {
              @Override
              public <Q, S> io.grpc.ServerCall.Listener<Q> interceptCall(
                  io.grpc.ServerCall<Q, S> call,
                  Metadata headers,
                  io.grpc.ServerCallHandler<Q, S> next) {
                receivedHeader.set(headers.get(BAGGAGE));
                startCallBaggage.set(Baggage.fromContext(Context.current()));
                return next.startCall(call, headers);
              }
            });
    server = NettyServerBuilder.forPort(0).addService(service).build().start();
    channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
    client = GreeterGrpc.newStub(channel);
  }

  @AfterEach
  void stopServer() throws Exception {
    if (channel != null) {
      channel.shutdownNow().awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }
    if (server != null) {
      server.shutdownNow().awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void contextInjectionDoesNotRequireActiveSpan(boolean withBaggage) {
    Metadata headers = new Metadata();
    try (ContextScope ignored = RequestContext.create(withBaggage).attach()) {
      assertNull(AgentTracer.activeSpan());
      ClientCallImplInstrumentation.StartContextPropagationAdvice.before(headers);
    }
    assertEquals(withBaggage ? HEADER : null, headers.get(BAGGAGE));
    assertNull(headers.get(Metadata.Key.of("traceparent", ASCII_STRING_MARSHALLER)));
  }

  @Test
  void ignoredOutboundMethodDoesNotPropagateCallerBaggage() throws Exception {
    CompletableFuture<String> response = new CompletableFuture<>();
    AgentSpan parent = AgentTracer.startSpan("test", "parent");
    try (ContextScope ignored = RequestContext.create(true).with(parent).attach()) {
      client.ignore(Request.getDefaultInstance(), responseObserver(response));
      assertEquals("abc 123", currentUser());
    } finally {
      parent.finish();
    }
    assertEquals("missing baggage", response.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertNull(receivedHeader.get());
    assertNull(startCallBaggage.get());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void invalidSpanSuppressesBaggageInjection(boolean blackhole) {
    Metadata headers = new Metadata();
    AgentSpan span = blackhole ? AgentTracer.blackholeSpan() : AgentTracer.noopSpan();
    try (ContextScope ignored = RequestContext.create(true).with(span).attach()) {
      ClientCallImplInstrumentation.StartContextPropagationAdvice.before(headers);
      assertEquals("abc 123", currentUser());
    }
    assertNull(headers.get(BAGGAGE));
    assertNull(headers.get(Metadata.Key.of("traceparent", ASCII_STRING_MARSHALLER)));
  }

  @Test
  void locallyCreatedBaggageIsEncodedAndPropagatedDownstream() throws Exception {
    CompletableFuture<String> response = new CompletableFuture<>();
    try (ContextScope ignored = RequestContext.create(true).attach()) {
      client.sayHello(Request.newBuilder().setName("relay").build(), responseObserver(response));
    }
    assertEquals("abc 123", response.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertEquals(HEADER, receivedHeader.get());
    assertEquals("abc 123", startCallBaggage.get().asMap().get("user.id"));
    assertNull(Baggage.fromContext(Context.current()));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void streamingCallbacksRetainBaggage(boolean injectFromContext) throws Exception {
    CompletableFuture<String> response = new CompletableFuture<>();
    StreamObserver<Response> requests;
    try (ContextScope ignored = RequestContext.create(injectFromContext).attach()) {
      requests = requestClient(injectFromContext).conversation(responseObserver(response));
    }
    // Send outside the initiating context so each server callback must restore the request context.
    requests.onNext(Response.newBuilder().setMessage("hello").build());
    requests.onCompleted();
    assertEquals("abc 123:hello", response.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertEquals("abc 123", completedBaggage.get().asMap().get("user.id"));
    assertEquals(HEADER, receivedHeader.get());
    assertNull(Baggage.fromContext(Context.current()));
  }

  private static String currentUser() {
    Baggage baggage = Baggage.fromContext(Context.current());
    return baggage == null ? "missing baggage" : baggage.asMap().get("user.id");
  }

  private static final class RequestContext {
    static Context create(boolean injectFromContext) {
      Map<String, String> items = new LinkedHashMap<>();
      items.put("user.id", "abc 123");
      items.put("tenant", "acme");
      return injectFromContext ? Context.root().with(Baggage.create(items)) : Context.root();
    }
  }

  private GreeterGrpc.GreeterStub requestClient(boolean injectFromContext) {
    return injectFromContext
        ? client
        : client.withInterceptors(
            new ClientInterceptor() {
              @Override
              public <Q, S> ClientCall<Q, S> interceptCall(
                  MethodDescriptor<Q, S> method, CallOptions options, Channel next) {
                return new ForwardingClientCall.SimpleForwardingClientCall<Q, S>(
                    next.newCall(method, options)) {
                  @Override
                  public void start(Listener<S> listener, Metadata headers) {
                    // Supply the W3C baggage header as an external caller would.
                    headers.put(BAGGAGE, HEADER);
                    super.start(listener, headers);
                  }
                };
              }
            });
  }

  private static StreamObserver<Response> responseObserver(CompletableFuture<String> result) {
    return new StreamObserver<Response>() {
      private String message;

      @Override
      public void onNext(Response response) {
        message = response.getMessage();
      }

      @Override
      public void onError(Throwable error) {
        result.completeExceptionally(error);
      }

      @Override
      public void onCompleted() {
        result.complete(message);
      }
    };
  }
}
