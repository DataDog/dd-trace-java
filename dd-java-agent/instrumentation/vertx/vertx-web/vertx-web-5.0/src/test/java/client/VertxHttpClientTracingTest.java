package client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.server.http.JavaTestHttpServer;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.DDSpan;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.JksOptions;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class VertxHttpClientTracingTest extends AbstractInstrumentationTest {
  private Vertx vertx;
  private HttpServer server;

  @BeforeEach
  void startServer() throws Exception {
    Buffer keystore;
    try (InputStream input = JavaTestHttpServer.class.getResourceAsStream("datadog.jks")) {
      keystore = Buffer.buffer(input.readAllBytes());
    }
    vertx = Vertx.vertx();
    server =
        await(
            vertx
                .createHttpServer(
                    new HttpServerOptions()
                        .setSsl(true)
                        .setUseAlpn(true)
                        .setKeyCertOptions(
                            new JksOptions().setValue(keystore).setPassword("datadog")))
                .requestHandler(request ->
                    request
                        .response()
                        .end(
                            request.getHeader("x-datadog-trace-id")
                                + "/"
                                + request.getHeader("x-datadog-parent-id")))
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
    HttpClient client =
        vertx.createHttpClient(
            new HttpClientOptions()
                .setSsl(true)
                .setUseAlpn(true)
                .setProtocolVersion(protocol)
                .setAlpnVersions(List.of(protocol))
                .setTrustAll(true)
                .setVerifyHost(false));
    AgentSpan parent = startSpan("test", "outbound");
    Object expectedCallbackSpan = parent;
    long parentSpanId = parent.getSpanId();
    String parentTraceId = parent.getTraceId().toString();
    AtomicReference<AgentSpan> headersCallbackSpan = new AtomicReference<>();
    AtomicReference<AgentSpan> bodyCallbackSpan = new AtomicReference<>();
    Future<Buffer> responseBody;
    try (ContextScope ignored = activateSpan(parent)) {
      responseBody =
          client
              .request(
                  new RequestOptions()
                      .setAbsoluteURI("https://localhost:" + server.actualPort() + "/traced")
                      .setMethod(HttpMethod.GET))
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
    String receivedHeaders;
    try {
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
        () -> {
          assertTrue(writer.waitForTracesMax(1, 5), "The outbound trace was not reported");
          List<DDSpan> clientSpans =
              writer.stream()
                  .flatMap(List::stream)
                  .filter(span -> "netty.client.request".contentEquals(span.getOperationName()))
                  .collect(Collectors.toList());
          assertEquals(1, clientSpans.size(), "HTTP client span count");
          DDSpan clientSpan = clientSpans.get(0);
          assertEquals(parentTraceId, clientSpan.getTraceId().toString());
          assertEquals(parentSpanId, clientSpan.getParentId());
          assertEquals("GET /traced", clientSpan.getResourceName().toString());
          assertEquals(200, clientSpan.getHttpStatusCode());
          assertEquals(
              parentTraceId + "/" + Long.toUnsignedString(clientSpan.getSpanId()),
              receivedHeaders,
              "Trace headers received by the server");
        });
  }

  private static <T> T await(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }
}
