package datadog.trace.instrumentation.apachehttpclient5;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.server.http.JavaTestHttpServer;
import datadog.trace.core.DDSpan;
import java.net.URI;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.hc.client5.http.async.methods.SimpleHttpRequests;
import org.apache.hc.client5.http.async.methods.SimpleRequestProducer;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.message.BasicHttpResponse;
import org.apache.hc.core5.http.nio.entity.StringAsyncEntityConsumer;
import org.apache.hc.core5.http.nio.support.AbstractAsyncResponseConsumer;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The client span reports the response the server sent, whatever the consumer makes of it. */
class AsyncReceivedResponseTest extends AbstractInstrumentationTest {
  private static JavaTestHttpServer server;
  private static CloseableHttpAsyncClient client;

  @BeforeAll
  static void start() {
    server =
        JavaTestHttpServer.httpServer(
            s -> s.handlers(h -> h.get("/missing", api -> api.getResponse().status(404).send())));
    client = HttpAsyncClients.createDefault();
    client.start();
  }

  @AfterAll
  static void stop() throws Exception {
    client.close();
    server.close();
  }

  /** A custom consumer that turns every response into a 200, as Alexey's example does. */
  private static final class SynthesizingConsumer
      extends AbstractAsyncResponseConsumer<HttpResponse, String> {
    SynthesizingConsumer() {
      super(new StringAsyncEntityConsumer());
    }

    @Override
    protected HttpResponse buildResult(HttpResponse response, String entity, ContentType type) {
      return new BasicHttpResponse(200);
    }

    @Override
    public void informationResponse(HttpResponse response, HttpContext context) {}
  }

  /** A consumer that rewrites the head it received and returns only the body. */
  private static final class MutatingConsumer
      extends AbstractAsyncResponseConsumer<String, String> {
    MutatingConsumer() {
      super(new StringAsyncEntityConsumer());
    }

    @Override
    protected String buildResult(HttpResponse response, String entity, ContentType type) {
      response.setCode(200);
      return entity;
    }

    @Override
    public void informationResponse(HttpResponse response, HttpContext context) {}
  }

  @Test
  void aConsumerRewritingTheHeadDoesNotHideTheServersStatus() throws Exception {
    URI uri = server.getAddress().resolve("/missing");
    client
        .execute(
            SimpleRequestProducer.create(SimpleHttpRequests.get(uri)), new MutatingConsumer(), null)
        .get(10, TimeUnit.SECONDS);

    blockUntilTracesMatch(traces -> clientSpan() != null);
    DDSpan span = clientSpan();
    assertNotNull(span);
    assertEquals(404, ((Number) span.getTag("http.status_code")).intValue());
  }

  @Test
  void aSynthesizedResultDoesNotHideTheServersStatus() throws Exception {
    URI uri = server.getAddress().resolve("/missing");
    HttpResponse result =
        client
            .execute(
                SimpleRequestProducer.create(SimpleHttpRequests.get(uri)),
                new SynthesizingConsumer(),
                null)
            .get(10, TimeUnit.SECONDS);
    assertEquals(200, result.getCode(), "the consumer should have replaced the response");

    blockUntilTracesMatch(traces -> clientSpan() != null);
    DDSpan span = clientSpan();
    assertNotNull(span);
    assertEquals(404, ((Number) span.getTag("http.status_code")).intValue());
  }

  private DDSpan clientSpan() {
    for (List<DDSpan> trace : writer) {
      for (DDSpan span : trace) {
        if ("http.request".contentEquals(span.getOperationName())
            && span.getTag("http.status_code") != null) {
          return span;
        }
      }
    }
    return null;
  }
}
