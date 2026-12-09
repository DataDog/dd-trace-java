package client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import datadog.trace.core.DDSpan;
import io.vertx.core.Future;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.impl.http2.multiplex.Http2MultiplexClientConnection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class VertxHttpClientMultiplexTracingTest extends AbstractVertxHttpClientTracingTest {
  @Test
  void tracesRequestsUsingTheHttp2MultiplexImplementation() throws Exception {
    CompletableFuture<HttpServerRequest> receivedRequest = new CompletableFuture<>();
    startServer(new HttpServerOptions(), receivedRequest::complete);
    HttpClient client =
        vertx.createHttpClient(
            new HttpClientOptions()
                .setProtocolVersion(HttpVersion.HTTP_2)
                .setHttp2ClearTextUpgrade(false)
                .setHttp2MultiplexImplementation(true));
    DDSpan parent = (DDSpan) startSpan("test", "outbound");
    String receivedHeaders;
    try {
      Future<String> responseBody =
          sendTracedRequest(
              HttpVersion.HTTP_2,
              options ->
                  client
                      .request(options)
                      .map(request -> {
                        assertInstanceOf(
                            Http2MultiplexClientConnection.class, request.connection());
                        return request;
                      }),
              "/multiplex",
              parent);
      // Complete the response after the parent scope closes and all callbacks are registered.
      respondWithTraceHeaders(await(receivedRequest));
      receivedHeaders = await(responseBody);
    } finally {
      parent.finish();
    }
    writer.waitUntilReported(parent, TRACE_REPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    assertEquals(1, writer.size(), "Trace count");
    List<DDSpan> trace = writer.firstTrace();
    assertEquals(2, trace.size(), "Span count");
    DDSpan clientSpan = trace.stream().filter(span -> span != parent).findFirst().orElseThrow();
    assertFalse(clientSpan.isError());
    assertClientSpan(parent, clientSpan, "/multiplex", receivedHeaders);
  }
}
