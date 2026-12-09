package client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.JksOptions;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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
    startServer(options);
  }

  private void startServer(HttpServerOptions options) throws Exception {
    vertx = Vertx.vertx();
    server =
        await(
            vertx
                .createHttpServer(options)
                .requestHandler(request -> {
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
                })
                .listen(0, "localhost"));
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
    startServer(new HttpServerOptions().setHttp2ClearTextEnabled(false));
    assertTracedRequest(HttpVersion.HTTP_1_1, h2cClient()::request);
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

  private HttpClientAgent client(HttpVersion protocol) {
    return vertx.createHttpClient(
        new HttpClientOptions()
            .setSsl(true)
            .setUseAlpn(true)
            .setProtocolVersion(protocol)
            .setAlpnVersions(List.of(protocol))
            .setTrustAll(true)
            .setVerifyHost(false));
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
    Object expectedCallbackSpan = parent;
    String parentTraceId = parent.getTraceId().toString();
    AtomicReference<AgentSpan> headersCallbackSpan = new AtomicReference<>();
    AtomicReference<AgentSpan> bodyCallbackSpan = new AtomicReference<>();
    String receivedHeaders;
    try {
      Future<Buffer> responseBody;
      try (ContextScope ignored = activateSpan(parent)) {
        responseBody =
            acquireRequest
                .apply(requestOptions("/traced"))
                .compose(HttpClientRequest::send)
                .compose(response -> {
                  assertEquals(protocol, response.version(), "Negotiated protocol");
                  assertEquals(200, response.statusCode());
                  headersCallbackSpan.set(activeSpan());
                  return response.body();
                })
                .map(body -> {
                  bodyCallbackSpan.set(activeSpan());
                  return body;
                });
      }
      receivedHeaders = await(responseBody).toString();
    } finally {
      parent.finish();
    }

    assertAll(
        () ->
            assertSame(
                expectedCallbackSpan, headersCallbackSpan.get(), "Response headers callback span"),
        () ->
            assertSame(expectedCallbackSpan, bodyCallbackSpan.get(), "Response body callback span"),
        () ->
            assertTrue(
                receivedHeaders.startsWith(parentTraceId + "/"),
                "Wire headers: " + receivedHeaders),
        () -> assertClientSpan(parent, receivedHeaders));
  }

  private void assertClientSpan(DDSpan parent, String receivedHeaders) throws Exception {
    DDSpan clientSpan = clientSpan(parent);
    String parentTraceId = parent.getTraceId().toString();
    assertEquals(parentTraceId, clientSpan.getTraceId().toString());
    assertEquals("GET /traced", clientSpan.getResourceName().toString());
    assertEquals(200, clientSpan.getHttpStatusCode());
    assertEquals(
        parentTraceId + "/" + Long.toUnsignedString(clientSpan.getSpanId()),
        receivedHeaders,
        "Trace headers received by the server");
  }

  private DDSpan clientSpan(DDSpan parent) throws Exception {
    writer.waitUntilReported(parent, 5, TimeUnit.SECONDS);
    List<DDSpan> clientSpans =
        writer.stream()
            .flatMap(List::stream)
            .filter(span -> "netty.client.request".contentEquals(span.getOperationName()))
            .collect(Collectors.toList());
    assertEquals(1, clientSpans.size(), "HTTP client span count");
    DDSpan clientSpan = clientSpans.get(0);
    assertEquals(parent.getSpanId(), clientSpan.getParentId());
    return clientSpan;
  }

  private static <T> T await(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }
}
