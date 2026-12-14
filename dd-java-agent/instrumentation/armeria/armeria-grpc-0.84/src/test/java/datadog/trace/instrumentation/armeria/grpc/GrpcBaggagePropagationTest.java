package datadog.trace.instrumentation.armeria.grpc;

import static datadog.trace.api.config.TraceInstrumentationConfig.GRPC_IGNORED_OUTBOUND_METHODS;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.blackholeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static io.grpc.Metadata.ASCII_STRING_MARSHALLER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.linecorp.armeria.client.ClientFactory;
import com.linecorp.armeria.client.Clients;
import com.linecorp.armeria.server.Server;
import com.linecorp.armeria.server.grpc.GrpcService;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.instrumentation.armeria.grpc.client.ClientCallImplInstrumentation;
import datadog.trace.test.junit.utils.config.WithConfig;
import example.GreeterGrpc;
import example.Helloworld.Request;
import example.Helloworld.Response;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.StreamObserver;
import io.netty.channel.nio.NioEventLoopGroup;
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
  private static final String USER_ID_KEY = "user.id";
  private static final String USER_ID = "abc 123";
  private static final String MISSING_BAGGAGE = "missing baggage";
  private static final String HEADER = USER_ID_KEY + "=abc%20123,tenant=acme";
  private final AtomicReference<String> receivedHeader = new AtomicReference<>();
  private final AtomicReference<Baggage> startCallBaggage = new AtomicReference<>();
  private final AtomicReference<Baggage> completedBaggage = new AtomicReference<>();
  private Server server;
  private ClientFactory clientFactory;

  private GreeterGrpc.GreeterStub client;

  @BeforeEach
  void startServer() throws Exception {
    ServerServiceDefinition service =
        ServerInterceptors.intercept(new BaggageGreeter(), new BaggageCaptureInterceptor());
    server =
        Server.builder().http(0).service(GrpcService.builder().addService(service).build()).build();
    server.start().join();
    clientFactory = ClientFactory.builder().workerGroup(new NioEventLoopGroup(2), true).build();
    client =
        Clients.builder("gproto+http://127.0.0.1:" + server.activeLocalPort())
            .factory(clientFactory)
            .build(GreeterGrpc.GreeterStub.class);
  }

  @AfterEach
  void stopServer() throws Exception {
    if (clientFactory != null) {
      clientFactory.close();
    }
    if (server != null) {
      server.stop().join();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void contextInjectionDoesNotRequireActiveSpan(boolean withBaggage) {
    Metadata headers = new Metadata();
    try (ContextScope ignored = BaggageContext.create(withBaggage).attach()) {
      assertNull(activeSpan());
      ClientCallImplInstrumentation.StartContextPropagationAdvice.before(headers);
    }
    assertEquals(withBaggage ? HEADER : null, headers.get(BAGGAGE));
    assertNull(headers.get(Metadata.Key.of("traceparent", ASCII_STRING_MARSHALLER)));
  }

  @Test
  void ignoredOutboundMethodDoesNotPropagateCallerBaggage() throws Exception {
    CompletableFuture<String> response = new CompletableFuture<>();
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = BaggageContext.create(true).with(parent).attach()) {
      client.ignore(Request.getDefaultInstance(), responseObserver(response));
      assertEquals(USER_ID, currentUser());
    } finally {
      parent.finish();
    }
    assertEquals(MISSING_BAGGAGE, response.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertNull(receivedHeader.get());
    assertNull(startCallBaggage.get());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void invalidSpanSuppressesBaggageInjection(boolean blackhole) {
    Metadata headers = new Metadata();
    AgentSpan span = blackhole ? blackholeSpan() : noopSpan();
    try (ContextScope ignored = BaggageContext.create(true).with(span).attach()) {
      ClientCallImplInstrumentation.StartContextPropagationAdvice.before(headers);
      assertEquals(USER_ID, currentUser());
    }
    assertNull(headers.get(BAGGAGE));
    assertNull(headers.get(Metadata.Key.of("traceparent", ASCII_STRING_MARSHALLER)));
  }

  @Test
  void locallyCreatedBaggageIsEncodedAndPropagatedDownstream() throws Exception {
    CompletableFuture<String> response = new CompletableFuture<>();
    try (ContextScope ignored = BaggageContext.create(true).attach()) {
      client.sayHello(Request.newBuilder().setName("relay").build(), responseObserver(response));
    }
    assertEquals(USER_ID, response.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertEquals(HEADER, receivedHeader.get());
    assertEquals(USER_ID, startCallBaggage.get().asMap().get(USER_ID_KEY));
    assertNull(Baggage.fromContext(Context.current()));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void streamingCallbacksRetainBaggage(boolean injectFromContext) throws Exception {
    CompletableFuture<String> response = new CompletableFuture<>();
    StreamObserver<Response> requests;
    try (ContextScope ignored = BaggageContext.create(injectFromContext).attach()) {
      requests = requestClient(injectFromContext).conversation(responseObserver(response));
    }
    // Send outside the initiating context so each server callback must restore the request context.
    requests.onNext(Response.newBuilder().setMessage("hello").build());
    requests.onCompleted();
    assertEquals(USER_ID + ":hello", response.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertEquals(USER_ID, completedBaggage.get().asMap().get(USER_ID_KEY));
    assertEquals(HEADER, receivedHeader.get());
    assertNull(Baggage.fromContext(Context.current()));
  }

  private final class BaggageGreeter extends GreeterGrpc.GreeterImplBase {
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
      return new BaggageStreamObserver(observer);
    }
  }

  private final class BaggageStreamObserver implements StreamObserver<Response> {
    private final StreamObserver<Response> delegate;

    private BaggageStreamObserver(StreamObserver<Response> delegate) {
      this.delegate = delegate;
    }

    @Override
    public void onNext(Response message) {
      delegate.onNext(
          Response.newBuilder().setMessage(currentUser() + ":" + message.getMessage()).build());
    }

    @Override
    public void onError(Throwable error) {
      delegate.onError(error);
    }

    @Override
    public void onCompleted() {
      completedBaggage.set(Baggage.fromContext(Context.current()));
      delegate.onCompleted();
    }
  }

  private final class BaggageCaptureInterceptor implements ServerInterceptor {
    @Override
    public <Q, S> ServerCall.Listener<Q> interceptCall(
        ServerCall<Q, S> call, Metadata headers, ServerCallHandler<Q, S> next) {
      receivedHeader.set(headers.get(BAGGAGE));
      startCallBaggage.set(Baggage.fromContext(Context.current()));
      return next.startCall(call, headers);
    }
  }

  private static String currentUser() {
    Baggage baggage = Baggage.fromContext(Context.current());
    return baggage == null ? MISSING_BAGGAGE : baggage.asMap().get(USER_ID_KEY);
  }

  private static final class BaggageContext {
    static Context create(boolean withBaggage) {
      Map<String, String> items = new LinkedHashMap<>();
      items.put(USER_ID_KEY, USER_ID);
      items.put("tenant", "acme");
      return withBaggage ? Context.root().with(Baggage.create(items)) : Context.root();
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
