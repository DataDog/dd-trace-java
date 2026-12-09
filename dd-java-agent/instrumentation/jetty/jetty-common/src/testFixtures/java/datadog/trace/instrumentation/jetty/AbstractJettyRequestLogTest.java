package datadog.trace.instrumentation.jetty;

import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Pattern;
import org.eclipse.jetty.server.LocalConnector;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.handler.DefaultHandler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public abstract class AbstractJettyRequestLogTest extends AbstractInstrumentationTest {
  @ParameterizedTest(name = "requestLogThrows={0}")
  @ValueSource(booleans = {false, true})
  protected void finishesServletSpan(boolean requestLogThrows) throws Exception {
    CountDownLatch requestLogged = new CountDownLatch(1);
    Server server = new Server();
    LocalConnector connector = new LocalConnector(server);
    server.addConnector(connector);
    server.setHandler(new DefaultHandler());
    server.setRequestLog((request, response) -> {
      requestLogged.countDown();
      if (requestLogThrows) {
        throw new IllegalStateException("Request log failed");
      }
    });
    try {
      server.start();
      LocalConnector.LocalEndPoint endPoint =
          connector.executeRequest(
              "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
      assertTrue(requestLogged.await(10, SECONDS), "Jetty did not reach request logging");
      String response = endPoint.getOutputString();
      assertTrue(response.startsWith("HTTP/1.1 404 "), response);
      assertTraces(
          trace(span().root().operationName(Pattern.compile("servlet\\.request")).type("web")));
      assertEquals(404, writer.firstTrace().get(0).getHttpStatusCode());
    } finally {
      server.stop();
    }
  }
}
