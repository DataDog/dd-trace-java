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

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.server.http.JavaTestHttpServer;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.DDSpan;
import io.netty.handler.codec.http2.Http2Error;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientConnection;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpConnectOptions;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.tabletest.junit.TableTest;

class VertxHttpClientTracingTest extends AbstractVertxHttpClientTracingTest {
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

  private static void handleRequest(HttpServerRequest request) {
    if ("/reset".equals(request.path())) {
      request.response().reset(Http2Error.CANCEL.code());
    } else {
      respondWithTraceHeaders(request);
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
  void tracesGrpcWebContentSentThroughTheHttpClient() throws Exception {
    startServer(true);
    HttpClient client = client(HttpVersion.HTTP_2);
    assertTracedRequest(
        HttpVersion.HTTP_2,
        options -> client.request(options.addHeader("content-type", "application/grpc-web+proto")));
  }

  @Test
  void keepsTheParentAndClientSpanInOneTraceWhenTheParentFinishesBeforeTheWrite() throws Exception {
    startServer(true);
    HttpClient client = client(HttpVersion.HTTP_2);
    DDSpan parent = (DDSpan) startSpan("test", "outbound");
    Future<HttpClientRequest> acquiring;
    try (ContextScope ignored = activateSpan(parent)) {
      acquiring = client.request(requestOptions("/delayed-write"));
    } finally {
      parent.finish();
    }

    HttpClientRequest request = await(acquiring);
    String receivedHeaders =
        await(request.send().compose(HttpClientResponse::body).map(Buffer::toString));

    assertClientSpan(parent, clientSpan(parent), "/delayed-write", receivedHeaders);
    assertEquals(1, writer.size(), "The root and HTTP client span must be reported together");
  }

  @Test
  void releasesTheParentTraceWhenTheRequestIsResetBeforeWriting() throws Exception {
    startServer(true);
    HttpClient client = client(HttpVersion.HTTP_2);
    DDSpan parent = (DDSpan) startSpan("test", "outbound");
    Future<HttpClientRequest> acquiring;
    try (ContextScope ignored = activateSpan(parent)) {
      acquiring = client.request(requestOptions("/unsent"));
    } finally {
      parent.finish();
    }

    HttpClientRequest request = await(acquiring);
    assertTrue(writer.isEmpty(), "The parent trace must stay pending until reset");
    await(request.reset());
    assertThrows(ExecutionException.class, () -> await(request.response()));

    writer.waitUntilReported(parent, TRACE_REPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    assertEquals(List.of(parent), writer.firstTrace());
  }

  @TableTest({
    "Scenario                    | captureOnAcquire",
    "no prior context            | false           ",
    "context captured on acquire | true            "
  })
  void doesNotCaptureTheWriteContextForCallbacksWhenCaptureIsDisabled(boolean captureOnAcquire)
      throws Exception {
    CompletableFuture<HttpServerRequest> receivedRequest = new CompletableFuture<>();
    startServer(true, receivedRequest::complete);
    HttpClient client = client(HttpVersion.HTTP_2);
    DDSpan acquisitionParent = captureOnAcquire ? (DDSpan) startSpan("test", "acquire") : null;
    DDSpan writeParent = (DDSpan) startSpan("test", "write");
    String path = "/capture-disabled";
    String receivedHeaders;
    try {
      Future<HttpClientRequest> acquiring;
      try (ContextScope ignored =
          acquisitionParent == null ? null : activateSpan(acquisitionParent)) {
        acquiring = client.request(requestOptions(path));
      }
      HttpClientRequest request = await(acquiring);
      Future<String> responseBody;
      try (ContextScope ignored = activateSpan(writeParent)) {
        boolean captureEnabled = Context.isCaptureEnabled();
        Context.setCaptureEnabled(false);
        try {
          responseBody =
              request
                  .send()
                  .compose(response -> {
                    assertSame(acquisitionParent, activeSpan(), "Response headers callback span");
                    return response.body();
                  })
                  .map(body -> {
                    assertSame(acquisitionParent, activeSpan(), "Response body callback span");
                    return body.toString();
                  });
        } finally {
          Context.setCaptureEnabled(captureEnabled);
        }
      }
      respondWithTraceHeaders(await(receivedRequest));
      receivedHeaders = await(responseBody);
    } finally {
      writeParent.finish();
      if (acquisitionParent != null) {
        acquisitionParent.finish();
      }
    }
    assertClientSpan(writeParent, clientSpan(writeParent), path, receivedHeaders);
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
      HttpServerRequest first = await(firstRequest);
      DDSpan secondParent = (DDSpan) startSpan("test", "second");
      String secondHeaders;
      try {
        Future<String> secondResponse =
            sendTracedRequest(HttpVersion.HTTP_2, client::request, "/second", secondParent);
        HttpServerRequest second = await(secondRequest);
        assertSame(first.connection(), second.connection(), "Requests must share one connection");
        long firstStreamId = first.streamId();
        long secondStreamId = second.streamId();
        assertTrue(
            firstStreamId > 0,
            "Expected a positive stream ID for the first request, got " + firstStreamId);
        assertTrue(
            secondStreamId > 0,
            "Expected a positive stream ID for the second request, got " + secondStreamId);
        assertNotEquals(firstStreamId, secondStreamId, "Requests must use different streams");

        respondWithTraceHeaders(second);
        secondHeaders = await(secondResponse);
      } finally {
        secondParent.finish();
      }
      assertClientSpan(secondParent, clientSpan(secondParent), "/second", secondHeaders);
      assertFalse(firstResponse.isComplete(), "First stream must still be pending");
      respondWithTraceHeaders(first);
      firstHeaders = await(firstResponse);
    } finally {
      firstParent.finish();
    }
    writer.waitUntilReported(firstParent, TRACE_REPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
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
                new HttpConnectOptions().setHost("localhost").setPort(serverPort()).setSsl(true));
      }
      connection = await(connecting);
    } finally {
      connectSpan.finish();
    }
    assertTrue(
        writer.waitForTracesMax(1, TRACE_REPORT_TIMEOUT_SECONDS),
        "The connect trace was not reported");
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
      assertSame(parent, await(callbackSpan));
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
      assertEquals(HttpVersion.HTTP_2, await(received).version());
      request.idleTimeout(100);
      ExecutionException failure = assertThrows(ExecutionException.class, () -> await(response));
      assertInstanceOf(TimeoutException.class, failure.getCause());
      assertSame(parent, await(callbackSpan));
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

  private DDSpan clientSpan(DDSpan parent) throws Exception {
    writer.waitUntilReported(parent, TRACE_REPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    List<DDSpan> spans = clientSpans();
    assertEquals(1, spans.size(), "HTTP client span count");
    return spanForParent(spans, parent);
  }

  private List<DDSpan> clientSpans() {
    return writer.stream()
        .flatMap(List::stream)
        .filter(span -> CLIENT_OPERATION.contentEquals(span.getOperationName()))
        .collect(Collectors.toList());
  }

  private static DDSpan spanForParent(List<DDSpan> spans, DDSpan parent) {
    return spans.stream()
        .filter(span -> span.getParentId() == parent.getSpanId())
        .findFirst()
        .orElseThrow(() -> new AssertionError("No HTTP client span for " + parent));
  }
}
