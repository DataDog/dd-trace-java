package client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.server.http.JavaTestHttpServer;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.DDSpan;
import io.netty.handler.codec.http2.Http2Error;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientConnection;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpConnectOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.JksOptions;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.tabletest.junit.TableTest;

class VertxHttpClientTracingTest extends AbstractInstrumentationTest {
  private Vertx vertx;
  private HttpServer server;

  private void startServer(boolean ssl) throws Exception {
    startServer(ssl, VertxHttpClientTracingTest::handleRequest);
  }

  private void startServer(boolean ssl, Handler<HttpServerRequest> handler) throws Exception {
    HttpServerOptions options = new HttpServerOptions();
    if (ssl) {
      try (InputStream input = JavaTestHttpServer.class.getResourceAsStream("datadog.jks")) {
        options
            .setSsl(true)
            .setUseAlpn(true)
            .setKeyCertOptions(
                new JksOptions()
                    .setValue(Buffer.buffer(input.readAllBytes()))
                    .setPassword("datadog"));
      }
    }
    startServer(options, handler);
  }

  private void startServer(HttpServerOptions options, Handler<HttpServerRequest> handler)
      throws Exception {
    vertx = Vertx.vertx();
    server = await(vertx.createHttpServer(options).requestHandler(handler).listen(0, "localhost"));
  }

  private static void handleRequest(HttpServerRequest request) {
    if ("/reset".equals(request.path())) {
      request.response().reset(Http2Error.CANCEL.code());
    } else {
      request
          .response()
          .end(
              request.getHeader("x-datadog-trace-id")
                  + "/"
                  + request.getHeader("x-datadog-parent-id"));
    }
  }

  @AfterEach
  void closeVertx() throws Exception {
    if (vertx != null) {
      await(vertx.close());
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = HttpVersion.class,
      names = {"HTTP_1_1", "HTTP_2"})
  void tracesRequestAndRestoresParentInResponseCallbacks(HttpVersion protocol) throws Exception {
    startServer(true);
    assertTracedRequest(protocol, client(protocol)::request);
  }

  @Test
  void reportsFirstH2cRequestWhileTheConnectionIsOpen() throws Exception {
    startServer(false);
    HttpClient client = h2cClient();
    assertTracedRequest(
        HttpVersion.HTTP_2,
        options ->
            client
                .request(options)
                .map(request -> {
                  assertEquals(HttpVersion.HTTP_1_1, request.version(), "Upgrade request protocol");
                  return request;
                }));
  }

  @Test
  void tracesHttp1ResponseWhenH2cUpgradeIsRejected() throws Exception {
    startServer(
        new HttpServerOptions().setHttp2ClearTextEnabled(false),
        VertxHttpClientTracingTest::handleRequest);
    assertTracedRequest(HttpVersion.HTTP_1_1, h2cClient()::request);
  }

  @TableTest({
    "Scenario            | tls  ",
    "TLS HTTP/2          | true ",
    "h2c prior knowledge | false"
  })
  void tracesConcurrentStreamsIndependentlyOnOneConnection(boolean tls) throws Exception {
    CompletableFuture<HttpServerRequest> firstRequest = new CompletableFuture<>();
    CompletableFuture<HttpServerRequest> secondRequest = new CompletableFuture<>();
    startServer(
        tls,
        request -> {
          if ("/first".equals(request.path())) {
            firstRequest.complete(request);
          } else {
            secondRequest.complete(request);
          }
        });
    HttpClientOptions options =
        tls
            ? tlsClientOptions(HttpVersion.HTTP_2)
            : new HttpClientOptions()
                .setProtocolVersion(HttpVersion.HTTP_2)
                .setHttp2ClearTextUpgrade(false);
    HttpClient client = vertx.createHttpClient(options, new PoolOptions().setHttp2MaxSize(1));
    DDSpan firstParent = (DDSpan) startSpan("test", "first");
    String firstHeaders;
    try {
      Future<String> firstResponse =
          sendTracedRequest(HttpVersion.HTTP_2, client::request, "/first", firstParent);
      HttpServerRequest first = firstRequest.get(10, TimeUnit.SECONDS);
      DDSpan secondParent = (DDSpan) startSpan("test", "second");
      String secondHeaders;
      try {
        Future<String> secondResponse =
            sendTracedRequest(HttpVersion.HTTP_2, client::request, "/second", secondParent);
        HttpServerRequest second = secondRequest.get(10, TimeUnit.SECONDS);
        assertSame(first.connection(), second.connection(), "Requests must share one connection");
        assertTrue(first.streamId() > 0 && second.streamId() > 0, "Expected HTTP/2 stream IDs");
        assertNotEquals(first.streamId(), second.streamId());

        handleRequest(second);
        secondHeaders = await(secondResponse);
      } finally {
        secondParent.finish();
      }
      assertClientSpan(secondParent, clientSpan(secondParent), "/second", secondHeaders);
      assertFalse(firstResponse.isComplete(), "First stream must still be pending");
      handleRequest(first);
      firstHeaders = await(firstResponse);
    } finally {
      firstParent.finish();
    }
    writer.waitUntilReported(firstParent, 5, TimeUnit.SECONDS);
    List<DDSpan> spans = clientSpans();
    assertEquals(2, spans.size(), "HTTP client span count");
    assertClientSpan(firstParent, spanForParent(spans, firstParent), "/first", firstHeaders);
  }

  @Test
  void releasesConnectContextAndTracesRequestsOnExplicitHttp2Connection() throws Exception {
    startServer(true);
    HttpClientAgent client = client(HttpVersion.HTTP_2);
    AgentSpan connectSpan = startSpan("test", "connect");
    HttpClientConnection connection;
    try {
      Future<HttpClientConnection> connecting;
      try (ContextScope ignored = activateSpan(connectSpan)) {
        connecting =
            client.connect(
                new HttpConnectOptions()
                    .setHost("localhost")
                    .setPort(server.actualPort())
                    .setSsl(true));
      }
      connection = await(connecting);
    } finally {
      connectSpan.finish();
    }
    assertTrue(writer.waitForTracesMax(1, 5), "The connect trace was not reported");
    assertTracedRequest(HttpVersion.HTTP_2, connection::request);
  }

  @TableTest({
    "Scenario   | tls  ",
    "TLS HTTP/2 | true ",
    "h2c        | false"
  })
  void finishesResetRequestWithErrorAndRestoresParent(boolean tls) throws Exception {
    startServer(tls);
    HttpClient client = tls ? client(HttpVersion.HTTP_2) : h2cClient();
    DDSpan parent = (DDSpan) startSpan("test", "outbound");
    CompletableFuture<AgentSpan> callbackSpan = new CompletableFuture<>();
    try {
      Future<HttpClientResponse> response;
      try (ContextScope ignored = activateSpan(parent)) {
        response =
            client
                .request(requestOptions("/reset"))
                .compose(HttpClientRequest::send)
                .onFailure(error -> callbackSpan.complete(activeSpan()));
      }
      assertThrows(ExecutionException.class, () -> await(response));
      assertSame(parent, callbackSpan.get(10, TimeUnit.SECONDS));
    } finally {
      parent.finish();
    }
    DDSpan span = clientSpan(parent);
    assertTrue(span.isError());
    assertEquals(0, span.getHttpStatusCode());
  }

  @Test
  void finishesTimedOutRequestWithErrorAndRestoresParent() throws Exception {
    CompletableFuture<HttpServerRequest> received = new CompletableFuture<>();
    startServer(true, received::complete);
    HttpClient client = client(HttpVersion.HTTP_2);
    DDSpan parent = (DDSpan) startSpan("test", "outbound");
    CompletableFuture<AgentSpan> callbackSpan = new CompletableFuture<>();
    try {
      Future<HttpClientRequest> acquiring;
      try (ContextScope ignored = activateSpan(parent)) {
        acquiring = client.request(requestOptions("/timeout"));
      }
      HttpClientRequest request = await(acquiring);
      Future<HttpClientResponse> response =
          request.send().onFailure(error -> callbackSpan.complete(activeSpan()));
      assertEquals(HttpVersion.HTTP_2, received.get(10, TimeUnit.SECONDS).version());
      request.idleTimeout(100);
      ExecutionException failure = assertThrows(ExecutionException.class, () -> await(response));
      assertInstanceOf(TimeoutException.class, failure.getCause());
      assertSame(parent, callbackSpan.get(10, TimeUnit.SECONDS));
    } finally {
      parent.finish();
    }
    DDSpan span = clientSpan(parent);
    assertEquals("GET /timeout", span.getResourceName().toString());
    assertTrue(span.isError());
    assertEquals(0, span.getHttpStatusCode());
  }

  private HttpClientAgent client(HttpVersion protocol) {
    return vertx.createHttpClient(tlsClientOptions(protocol));
  }

  private static HttpClientOptions tlsClientOptions(HttpVersion protocol) {
    return new HttpClientOptions()
        .setSsl(true)
        .setUseAlpn(true)
        .setProtocolVersion(protocol)
        .setAlpnVersions(List.of(protocol))
        .setTrustAll(true)
        .setVerifyHost(false);
  }

  private HttpClient h2cClient() {
    return vertx.createHttpClient(
        new HttpClientOptions()
            .setProtocolVersion(HttpVersion.HTTP_2)
            .setHttp2ClearTextUpgrade(true)
            .setHttp2ClearTextUpgradeWithPreflightRequest(false)
            .setHttp2KeepAliveTimeout(0));
  }

  private RequestOptions requestOptions(String path) {
    return new RequestOptions()
        .setHost("localhost")
        .setPort(server.actualPort())
        .setURI(path)
        .setMethod(HttpMethod.GET);
  }

  private void assertTracedRequest(
      HttpVersion protocol, Function<RequestOptions, Future<HttpClientRequest>> acquireRequest)
      throws Exception {
    DDSpan parent = (DDSpan) startSpan("test", "outbound");
    String receivedHeaders;
    try {
      receivedHeaders = await(sendTracedRequest(protocol, acquireRequest, "/traced", parent));
    } finally {
      parent.finish();
    }
    assertClientSpan(parent, clientSpan(parent), "/traced", receivedHeaders);
  }

  private Future<String> sendTracedRequest(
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

  private static void assertClientSpan(
      DDSpan parent, DDSpan clientSpan, String path, String receivedHeaders) {
    assertEquals(parent.getTraceId(), clientSpan.getTraceId());
    assertEquals("GET " + path, clientSpan.getResourceName().toString());
    assertEquals(200, clientSpan.getHttpStatusCode());
    assertEquals(
        parent.getTraceId() + "/" + Long.toUnsignedString(clientSpan.getSpanId()),
        receivedHeaders,
        "Trace headers received by the server");
  }

  private DDSpan clientSpan(DDSpan parent) throws Exception {
    writer.waitUntilReported(parent, 5, TimeUnit.SECONDS);
    List<DDSpan> spans = clientSpans();
    assertEquals(1, spans.size(), "HTTP client span count");
    return spanForParent(spans, parent);
  }

  private List<DDSpan> clientSpans() {
    return writer.stream()
        .flatMap(List::stream)
        .filter(span -> "netty.client.request".contentEquals(span.getOperationName()))
        .collect(Collectors.toList());
  }

  private static DDSpan spanForParent(List<DDSpan> spans, DDSpan parent) {
    return spans.stream()
        .filter(span -> span.getParentId() == parent.getSpanId())
        .findFirst()
        .orElseThrow(() -> new AssertionError("No HTTP client span for " + parent));
  }

  private static <T> T await(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }
}
