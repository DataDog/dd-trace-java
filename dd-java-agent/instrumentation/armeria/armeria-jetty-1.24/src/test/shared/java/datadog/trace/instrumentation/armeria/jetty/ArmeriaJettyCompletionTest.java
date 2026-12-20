package datadog.trace.instrumentation.armeria.jetty;

import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.bootstrap.instrumentation.decorator.HttpServerDecorator.DD_CONTEXT_ATTRIBUTE;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.linecorp.armeria.server.Server;
import com.linecorp.armeria.server.jetty.JettyService;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.utils.OkHttpUtils;
import datadog.trace.api.gateway.Events;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.IGSpanInfo;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.api.gateway.Subscription;
import datadog.trace.api.gateway.SubscriptionService;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import okhttp3.Request;
import okhttp3.Response;
import org.eclipse.jetty.server.RequestLog;
import org.eclipse.jetty.server.handler.DefaultHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

class ArmeriaJettyCompletionTest extends AbstractInstrumentationTest {
  @Test
  void finishesServletSpanWhenRequestLogThrows() throws Exception {
    CountDownLatch requestLogged = new CountDownLatch(1);
    AtomicReference<org.eclipse.jetty.server.Request> loggedRequest = new AtomicReference<>();
    AtomicInteger requestEnds = new AtomicInteger();
    Server armeria =
        armeriaServer((request, response) -> {
          loggedRequest.set(request);
          requestLogged.countDown();
          throw new IllegalStateException("Request log failed");
        });
    Events<Object> events = Events.get();
    SubscriptionService subscriptions = tracer.getSubscriptionService(RequestContextSlot.IAST);
    Subscription requestStart =
        subscriptions.registerCallback(
            events.requestStarted(),
            new Supplier<Flow<Object>>() {
              @Override
              public Flow<Object> get() {
                return new Flow.ResultFlow<>(requestEnds);
              }
            });
    Subscription requestEnd =
        subscriptions.registerCallback(
            events.requestEnded(),
            new BiFunction<RequestContext, IGSpanInfo, Flow<Void>>() {
              @Override
              public Flow<Void> apply(RequestContext context, IGSpanInfo span) {
                if (context.getData(RequestContextSlot.IAST) == requestEnds) {
                  requestEnds.incrementAndGet();
                }
                return Flow.ResultFlow.empty();
              }
            });
    try {
      armeria.start().get(10, SECONDS);
      Request request =
          new Request.Builder().url("http://localhost:" + armeria.activeLocalPort() + "/").build();
      try (Response response = OkHttpUtils.client(10, 10, SECONDS).newCall(request).execute()) {
        assertEquals(404, response.code());
      }

      assertTrue(requestLogged.await(10, SECONDS), "Jetty did not reach the request log");
      // Drain the single worker after the request reaches Jetty's completion path.
      armeria.config().blockingTaskExecutor().submit(() -> {}).get(10, SECONDS);
      assertNull(loggedRequest.get().getAttribute(DD_CONTEXT_ATTRIBUTE), "Armeria did not recycle");
      assertEquals(1, requestEnds.get(), "Expected one servlet span completion");
      assertServletRequestSpan();
    } finally {
      try {
        armeria.stop().get(10, SECONDS);
      } finally {
        requestEnd.cancel();
        requestStart.cancel();
      }
    }
  }

  @Test
  @EnabledIfSystemProperty(named = "test.dd.armeriaDeferredContinue", matches = "true")
  void finishesServletSpanWhenChannelIsCreatedAfterServeReturns() throws Exception {
    CountDownLatch requestLogged = new CountDownLatch(1);
    Server armeria = armeriaServer((request, response) -> requestLogged.countDown());
    try {
      armeria.start().get(10, SECONDS);
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", armeria.activeLocalPort()), 10_000);
        socket.setSoTimeout(10_000);
        BufferedReader input =
            new BufferedReader(new InputStreamReader(socket.getInputStream(), US_ASCII));
        OutputStream output = socket.getOutputStream();
        byte[] body = "hello".getBytes(US_ASCII);
        String headers =
            "POST / HTTP/1.1\r\n"
                + "Host: localhost\r\n"
                + "Expect: 100-continue\r\n"
                + "Content-Length: "
                + body.length
                + "\r\n"
                + "Connection: close\r\n\r\n";
        output.write(headers.getBytes(US_ASCII));
        output.flush();

        // Armeria 1.43 sends 100 Continue when JettyService starts aggregating the request.
        // With the body still pending, serve() returns before the Jetty channel is created.
        assertHttpStatus(input, 100);
        output.write(body);
        output.flush();
        assertHttpStatus(input, 404);
        while (input.readLine() != null) {
          // Consume the final response before closing the socket.
        }
      }

      assertTrue(requestLogged.await(10, SECONDS), "Jetty did not complete the request");
      assertServletRequestSpan();
    } finally {
      armeria.stop().get(10, SECONDS);
    }
  }

  private static Server armeriaServer(RequestLog requestLog) {
    org.eclipse.jetty.server.Server jetty = new org.eclipse.jetty.server.Server();
    jetty.setHandler(new DefaultHandler());
    jetty.setRequestLog(requestLog);
    return Server.builder()
        .http(0)
        .blockingTaskExecutor(1)
        .serviceUnder("/", JettyService.of(jetty))
        .build();
  }

  private void assertServletRequestSpan() {
    assertTraces(
        trace(span().root().operationName(Pattern.compile("servlet\\.request")).type("web")));
  }

  private static void assertHttpStatus(BufferedReader input, int expectedStatus)
      throws IOException {
    String statusLine = input.readLine();
    assertNotNull(statusLine, "Missing HTTP status line");
    assertTrue(
        statusLine.startsWith("HTTP/1.1 " + expectedStatus + " "),
        () -> "Expected HTTP " + expectedStatus + " but received " + statusLine);
    String header;
    do {
      header = input.readLine();
      assertNotNull(header, "Incomplete HTTP response headers");
    } while (!header.isEmpty());
  }
}
