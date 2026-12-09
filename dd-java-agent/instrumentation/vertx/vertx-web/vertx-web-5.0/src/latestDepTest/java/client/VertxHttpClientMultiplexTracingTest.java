package client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.core.DDSpan;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.impl.http2.multiplex.Http2MultiplexClientConnection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class VertxHttpClientMultiplexTracingTest extends AbstractInstrumentationTest {
  @Test
  void tracesRequestsUsingTheHttp2MultiplexImplementation() throws Exception {
    Vertx vertx = Vertx.vertx();
    try {
      CompletableFuture<HttpServerRequest> receivedRequest = new CompletableFuture<>();
      HttpServer server =
          await(
              vertx
                  .createHttpServer()
                  .requestHandler(receivedRequest::complete)
                  .listen(0, "localhost"));
      HttpClient client =
          vertx.createHttpClient(
              new HttpClientOptions()
                  .setProtocolVersion(HttpVersion.HTTP_2)
                  .setHttp2ClearTextUpgrade(false)
                  .setHttp2MultiplexImplementation(true));
      DDSpan parent = (DDSpan) startSpan("test", "outbound");
      String receivedHeaders;
      try {
        Future<String> responseBody;
        try (ContextScope ignored = activateSpan(parent)) {
          responseBody =
              client
                  .request(
                      new RequestOptions()
                          .setHost("localhost")
                          .setPort(server.actualPort())
                          .setURI("/multiplex"))
                  .compose(request -> {
                    assertInstanceOf(Http2MultiplexClientConnection.class, request.connection());
                    return request.send();
                  })
                  .compose(response -> {
                    assertEquals(HttpVersion.HTTP_2, response.version());
                    assertEquals(200, response.statusCode());
                    assertSame(parent, activeSpan(), "Response headers callback span");
                    return response.body();
                  })
                  .map(body -> {
                    assertSame(parent, activeSpan(), "Response body callback span");
                    return body.toString();
                  });
        }
        // Complete the response after the parent scope closes and all callbacks are registered.
        HttpServerRequest request = receivedRequest.get(10, TimeUnit.SECONDS);
        request
            .response()
            .end(
                request.getHeader("x-datadog-trace-id")
                    + "/"
                    + request.getHeader("x-datadog-parent-id"));
        receivedHeaders = await(responseBody);
      } finally {
        parent.finish();
      }
      writer.waitUntilReported(parent, 5, TimeUnit.SECONDS);
      assertEquals(1, writer.size(), "Trace count");
      List<DDSpan> trace = writer.firstTrace();
      assertEquals(2, trace.size(), "Span count");
      DDSpan clientSpan = trace.stream().filter(span -> span != parent).findFirst().orElseThrow();
      assertEquals("netty.client.request", clientSpan.getOperationName().toString());
      assertEquals("GET /multiplex", clientSpan.getResourceName().toString());
      assertEquals(parent.getSpanId(), clientSpan.getParentId());
      assertEquals(200, clientSpan.getHttpStatusCode());
      assertFalse(clientSpan.isError());
      assertEquals(
          parent.getTraceId() + "/" + Long.toUnsignedString(clientSpan.getSpanId()),
          receivedHeaders,
          "Trace headers received by the server");
    } finally {
      await(vertx.close());
    }
  }

  private static <T> T await(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }
}
