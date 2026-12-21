import static datadog.trace.api.gateway.Events.EVENTS;
import static datadog.trace.api.gateway.RequestContextSlot.APPSEC;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datadog.appsec.AppSecSystem;
import com.datadog.appsec.gateway.AppSecRequestContext;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.gateway.CallbackProvider;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.logging.TestLogCollector;
import example.GreeterGrpc;
import example.Helloworld;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpVersion;
import io.vertx.grpcio.server.GrpcIoServer;
import io.vertx.grpcio.server.GrpcIoServiceBridge;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@WithConfig(key = "appsec.enabled", value = "true")
@WithConfig(key = "appsec.rasp.enabled", value = "true")
@WithConfig(key = "api-security.enabled", value = "false")
@WithConfig(key = "remote_config.enabled", value = "false")
class VertxGrpcAppSecDeadlineForkedTest extends AbstractInstrumentationTest {
  @BeforeAll
  static void startAppSec() {
    AppSecSystem.start(tracer.getSubscriptionService(APPSEC), new SharedCommunicationObjects());
    assertTrue(AppSecSystem.isActive());
  }

  @AfterAll
  static void stopAppSec() {
    AppSecSystem.stop();
  }

  @BeforeEach
  void captureCallbackErrors() {
    TestLogCollector.enable();
  }

  @AfterEach
  void verifyCallbackErrors() {
    try {
      assertFalse(
          TestLogCollector.drainCapturedLogs().stream()
              .anyMatch(log -> "Callback for {} threw.".equals(log.template)));
    } finally {
      TestLogCollector.disable();
    }
  }

  @Test
  void handlerCanCallAppSecAfterDeadlineEndsRequest() throws Exception {
    CompletableFuture<AgentSpan> handlerStarted = new CompletableFuture<>();
    CountDownLatch resumeHandler = new CountDownLatch(1);
    CompletableFuture<AgentSpan> handlerFinished = new CompletableFuture<>();
    CallbackProvider callbacks = tracer.getCallbackProvider(APPSEC);
    ExecutorService worker = Executors.newSingleThreadExecutor();
    GreeterGrpc.GreeterImplBase service =
        new GreeterGrpc.GreeterImplBase() {
          @Override
          public void sayHello(
              Helloworld.Request request, StreamObserver<Helloworld.Response> observer) {
            AgentSpan span = activeSpan();
            // Keep the event loop free to expire the deadline while handler work is paused.
            worker.execute(() -> {
              try (ContextScope scope = activateSpan(span)) {
                assertNotNull(span);
                RequestContext requestContext = span.getRequestContext();
                AppSecRequestContext appsec = requestContext.getData(APPSEC);
                assertNotNull(appsec);
                assertFalse(appsec.isWafContextClosed());
                assertFalse(
                    callbacks
                        .getCallback(EVENTS.fileLoaded())
                        .apply(requestContext, "/tmp/safe")
                        .getAction()
                        .isBlocking());
                int evaluations = appsec.getRaspMetricsCounter().get();
                assertTrue(evaluations > 0, "The real WAF must run before expiry");
                handlerStarted.complete(span);

                assertTrue(resumeHandler.await(20, SECONDS));
                assertSame(span, activeSpan());
                assertSame(appsec, activeSpan().getRequestContext().getData(APPSEC));
                assertTrue(appsec.isWafContextClosed(), "The deadline must end AppSec first");
                Flow<Void> message =
                    callbacks
                        .getCallback(EVENTS.grpcServerRequestMessage())
                        .apply(requestContext, request);
                Flow<Void> file =
                    callbacks.getCallback(EVENTS.fileLoaded()).apply(requestContext, "/etc/passwd");
                assertFalse(message.getAction().isBlocking());
                assertFalse(file.getAction().isBlocking());
                assertTrue(appsec.isWafContextClosed());
                assertEquals(evaluations, appsec.getRaspMetricsCounter().get());
                assertFalse(appsec.hasWafErrors());
                try {
                  observer.onError(Status.CANCELLED.asRuntimeException());
                } catch (IllegalStateException ignored) {
                  // The transport may reject a response after the deadline.
                }
                handlerFinished.complete(span);
              } catch (Throwable error) {
                handlerFinished.completeExceptionally(error);
                handlerStarted.completeExceptionally(error);
              }
            });
          }
        };

    Vertx vertx = Vertx.vertx();
    HttpClient client = null;
    try {
      GrpcIoServer grpc = GrpcIoServer.server(vertx);
      GrpcIoServiceBridge.bridge(service).bind(grpc);
      HttpServer server =
          vertx
              .createHttpServer(new HttpServerOptions().setHost("127.0.0.1").setPort(0))
              .requestHandler(grpc)
              .listen()
              .await(10, SECONDS);
      client =
          vertx.createHttpClient(
              new HttpClientOptions()
                  .setHttp2ClearTextUpgrade(false)
                  .setProtocolVersion(HttpVersion.HTTP_2));
      byte[] message = Helloworld.Request.newBuilder().setName("hold").build().toByteArray();
      // A raw HTTP/2 client leaves the deadline entirely to the server.
      io.vertx.core.Future<String> response =
          client
              .request(
                  HttpMethod.POST,
                  server.actualPort(),
                  "127.0.0.1",
                  "/" + GreeterGrpc.getSayHelloMethod().getFullMethodName())
              .compose(request ->
                  request
                      .putHeader("content-type", "application/grpc")
                      .putHeader("grpc-timeout", "3S")
                      .send(
                          Buffer.buffer()
                              .appendByte((byte) 0)
                              .appendInt(message.length)
                              .appendBytes(message)))
              .compose(reply -> {
                assertEquals(200, reply.statusCode());
                String status = reply.getHeader("grpc-status");
                return status != null
                    ? io.vertx.core.Future.succeededFuture(status)
                    : reply.body().map(body -> reply.trailers().get("grpc-status"));
              });

      AgentSpan inFlight = handlerStarted.get(5, SECONDS);
      assertEquals("4", response.await(5, SECONDS));
      AppSecRequestContext appsec = inFlight.getRequestContext().getData(APPSEC);
      assertTrue(appsec.isWafContextClosed());
      assertTrue(((DDSpan) inFlight).isFinished());
      resumeHandler.countDown();
      assertSame(inFlight, handlerFinished.get(5, SECONDS));
      writer.waitForTraces(1);
      DDSpan span =
          writer.firstTrace().stream()
              .filter(candidate -> "grpc.server".contentEquals(candidate.getOperationName()))
              .findFirst()
              .orElseThrow(AssertionError::new);
      assertEquals("DEADLINE_EXCEEDED", span.getTag("grpc.status.code").toString());
      assertTrue(span.isError());
      assertEquals(1, ((Number) span.getTag("_dd.appsec.enabled")).intValue());
      assertNotNull(span.getTag("_dd.appsec.waf.duration"));
      assertNotNull(span.getTag("_dd.appsec.rasp.duration"));
      assertEquals(inFlight.getSpanId(), span.getSpanId());
      tracer.flush();
      assertEquals(1, writer.size());
    } finally {
      resumeHandler.countDown();
      worker.shutdownNow();
      assertTrue(worker.awaitTermination(5, SECONDS));
      try {
        if (client != null) {
          client.close().await(5, SECONDS);
        }
      } finally {
        vertx.close().await(5, SECONDS);
      }
    }
  }
}
