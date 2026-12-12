package client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.core.DDSpan;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;

abstract class AbstractVertxHttpClientTracingTest extends AbstractInstrumentationTest {
  static final String CLIENT_OPERATION = "netty.client.request";
  static final int TRACE_REPORT_TIMEOUT_SECONDS = 5;
  private static final int REQUEST_TIMEOUT_SECONDS = 10;

  Vertx vertx;
  private HttpServer server;

  void startServer(HttpServerOptions options, Handler<HttpServerRequest> handler) throws Exception {
    vertx = Vertx.vertx();
    server = await(vertx.createHttpServer(options).requestHandler(handler).listen(0, "localhost"));
  }

  static void respondWithTraceHeaders(HttpServerRequest request) {
    request
        .response()
        .end(
            request.getHeader("x-datadog-trace-id")
                + "/"
                + request.getHeader("x-datadog-parent-id"));
  }

  @AfterEach
  void closeVertx() throws Exception {
    if (vertx != null) {
      await(vertx.close());
    }
  }

  int serverPort() {
    return server.actualPort();
  }

  RequestOptions requestOptions(String path) {
    return new RequestOptions()
        .setHost("localhost")
        .setPort(serverPort())
        .setURI(path)
        .setMethod(HttpMethod.GET);
  }

  Future<String> sendTracedRequest(
      HttpVersion protocol,
      Function<RequestOptions, Future<HttpClientRequest>> acquireRequest,
      String path,
      DDSpan parent) {
    try (ContextScope ignored = activateSpan(parent)) {
      return acquireRequest
          .apply(requestOptions(path))
          .compose(HttpClientRequest::send)
          .compose(response -> {
            assertEquals(protocol, response.version(), "Negotiated protocol");
            assertEquals(200, response.statusCode());
            assertSame(parent, activeSpan(), "Response headers callback span for " + path);
            return response.body();
          })
          .map(body -> {
            assertSame(parent, activeSpan(), "Response body callback span for " + path);
            return body.toString();
          });
    }
  }

  static void assertClientSpan(
      DDSpan parent, DDSpan clientSpan, String path, String receivedHeaders) {
    assertEquals(CLIENT_OPERATION, clientSpan.getOperationName().toString());
    assertEquals(parent.getSpanId(), clientSpan.getParentId());
    assertEquals(parent.getTraceId(), clientSpan.getTraceId());
    assertEquals("GET " + path, clientSpan.getResourceName().toString());
    assertEquals(200, clientSpan.getHttpStatusCode());
    assertEquals(
        parent.getTraceId() + "/" + Long.toUnsignedString(clientSpan.getSpanId()),
        receivedHeaders,
        "Trace headers received by the server");
  }

  static <T> T await(Future<T> future)
      throws InterruptedException, ExecutionException, TimeoutException {
    return await(future.toCompletionStage().toCompletableFuture());
  }

  static <T> T await(CompletableFuture<T> future)
      throws InterruptedException, ExecutionException, TimeoutException {
    return future.get(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }
}
