package datadog.trace.instrumentation.googlehttpclient;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.api.client.http.GenericUrl;
import com.google.api.client.http.HttpRequest;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.sun.net.httpserver.HttpServer;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.core.DDSpan;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/**
 * Local server answering every request with the status set in {@link #RESPONSE_STATUS} and a
 * {@value #REQUEST_ID_HEADER} response header, to check how the Google HTTP client span is tagged
 * for non-2xx statuses.
 */
abstract class AbstractGoogleHttpClientErrorTest extends AbstractInstrumentationTest {

  static final String REQUEST_ID_HEADER = "X-Request-Id";
  static final String REQUEST_ID = "request-id-from-server";

  static final AtomicInteger RESPONSE_STATUS = new AtomicInteger();

  private static HttpServer server;

  @BeforeAll
  static void startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          byte[] body = "{\"error\":\"mocked error\"}".getBytes(UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.getResponseHeaders().add(REQUEST_ID_HEADER, REQUEST_ID);
          exchange.sendResponseHeaders(RESPONSE_STATUS.get(), body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
  }

  @AfterAll
  static void stopServer() {
    if (server != null) {
      server.stop(0);
    }
  }

  static HttpRequest buildRequest(boolean throwExceptionOnExecuteError) throws IOException {
    GenericUrl url = new GenericUrl("http://localhost:" + server.getAddress().getPort() + "/error");
    return new NetHttpTransport()
        .createRequestFactory()
        .buildGetRequest(url)
        .setThrowExceptionOnExecuteError(throwExceptionOnExecuteError);
  }

  static DDSpan clientSpan() throws Exception {
    writer.waitForTraces(1);
    List<DDSpan> spans =
        writer.get(0).stream()
            .filter(span -> "google-http-client".equals(String.valueOf(span.getTag("component"))))
            .collect(Collectors.toList());
    assertEquals(1, spans.size(), "expected a single google-http-client span, got " + writer);
    return spans.get(0);
  }
}
