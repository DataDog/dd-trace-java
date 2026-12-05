package datadog.trace.instrumentation.armeria.grpc;

import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE;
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
import datadog.trace.bootstrap.instrumentation.api.Baggage;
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
class GrpcBaggagePropagationTest extends AbstractInstrumentationTest {
  private static final Metadata.Key<String> BAGGAGE =
      Metadata.Key.of("baggage", ASCII_STRING_MARSHALLER);
  private static final long RESPONSE_TIMEOUT_SECONDS = 10;
  private static final String HEADER = "user.id=abc%20123,tenant=acme";
  private final AtomicReference<String> receivedHeader = new AtomicReference<>();
  private final AtomicReference<Baggage> startCallBaggage = new AtomicReference<>();
  private final AtomicReference<Baggage> completedBaggage = new AtomicReference<>();
  private Server server;
  private ClientFactory clientFactory;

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
