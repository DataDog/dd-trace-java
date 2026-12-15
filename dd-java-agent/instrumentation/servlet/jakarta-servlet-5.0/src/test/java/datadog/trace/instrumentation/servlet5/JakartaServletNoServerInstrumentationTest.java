package datadog.trace.instrumentation.servlet5;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.DDTraceId;
import datadog.trace.core.DDSpan;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Checks that the Jakarta Servlet 5 instrumentation creates the {@code servlet.request} server span
 * when no server instrumentation did (WebLogic 15).
 *
 * <p>Embedded Tomcat 10 serves plain {@code jakarta.servlet.http.HttpServlet}s. No Tomcat
 * instrumentation is on this module's test classpath, so nothing creates a server span before the
 * servlet runs. That is the WebLogic 15 situation: dd-trace-java has no WebLogic server
 * instrumentation, so only the Jakarta Servlet 5 instrumentation can create the span, as {@code
 * Servlet3Advice} does for javax.
 */
class JakartaServletNoServerInstrumentationTest extends AbstractInstrumentationTest {

  @TempDir static File baseDir;

  static Tomcat tomcat;
  static int port;

  public static class HelloServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
      resp.setContentType("text/plain");
      resp.getWriter().write("hello");
    }
  }

  public static class ErrorServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException {
      throw new ServletException(new IllegalStateException("boom"));
    }
  }

  public static class AsyncServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
      AsyncContext async = req.startAsync();
      async.start(() -> {
        try {
          resp.setContentType("text/plain");
          resp.getWriter().write("async");
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
        async.complete();
      });
    }
  }

  @BeforeAll
  static void startTomcat() throws Exception {
    tomcat = new Tomcat();
    tomcat.setBaseDir(baseDir.getAbsolutePath());
    tomcat.setPort(0);
    Context ctx = tomcat.addContext("", baseDir.getAbsolutePath());
    Tomcat.addServlet(ctx, "hello", new HelloServlet());
    ctx.addServletMappingDecoded("/hello", "hello");
    Tomcat.addServlet(ctx, "error", new ErrorServlet());
    ctx.addServletMappingDecoded("/error", "error");
    Wrapper async = Tomcat.addServlet(ctx, "async", new AsyncServlet());
    async.setAsyncSupported(true);
    ctx.addServletMappingDecoded("/async", "async");
    tomcat.getConnector();
    tomcat.start();
    port = tomcat.getConnector().getLocalPort();
  }

  @AfterAll
  static void stopTomcat() throws Exception {
    if (tomcat != null) {
      tomcat.stop();
      tomcat.destroy();
    }
  }

  @Test
  void jakartaServletCreatesServerSpanWithoutServerInstrumentation() throws Exception {
    String response = get(port, "/hello");
    assertTrue(response.startsWith("HTTP/1.1 200"), response);

    DDSpan span = assertServletRequestSpan();
    assertEquals(200, span.getTag("http.status_code"));
    assertEquals("GET", span.getTag("http.method"));
    assertEquals("GET /hello", span.getResourceName().toString());
    assertFalse(span.isError());
  }

  @Test
  void extractsDistributedContext() throws Exception {
    String response =
        get(port, "/hello", "x-datadog-trace-id: 123\r\nx-datadog-parent-id: 456\r\n");
    assertTrue(response.startsWith("HTTP/1.1 200"), response);

    DDSpan span = assertServletRequestSpan();
    assertEquals(DDTraceId.from(123), span.getTraceId());
    assertEquals(456, span.getParentId());
  }

  @Test
  void marksThrownExceptionAsError() throws Exception {
    String response = get(port, "/error");
    assertTrue(response.startsWith("HTTP/1.1 500"), response);

    DDSpan span = assertServletRequestSpan();
    assertEquals(500, span.getTag("http.status_code"));
    assertTrue(span.isError());
    assertEquals(IllegalStateException.class.getName(), span.getTag("error.type"));
  }

  @Test
  void finishesSpanWhenAsyncRequestCompletes() throws Exception {
    String response = get(port, "/async");
    assertTrue(response.startsWith("HTTP/1.1 200"), response);
    assertTrue(response.endsWith("async"), response);

    DDSpan span = assertServletRequestSpan();
    assertEquals(200, span.getTag("http.status_code"));
    assertFalse(span.isError());
  }

  static String get(int port, String path) throws IOException {
    return get(port, path, "");
  }

  /** Raw socket so no HTTP client instrumentation adds a span of its own. */
  static String get(int port, String path, String extraHeaders) throws IOException {
    try (Socket socket = new Socket("localhost", port)) {
      OutputStream out = socket.getOutputStream();
      out.write(
          ("GET "
                  + path
                  + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                  + extraHeaders
                  + "\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      InputStream in = socket.getInputStream();
      ByteArrayOutputStream buf = new ByteArrayOutputStream();
      byte[] chunk = new byte[1024];
      int n;
      while ((n = in.read(chunk)) != -1) {
        buf.write(chunk, 0, n);
      }
      return new String(buf.toByteArray(), StandardCharsets.US_ASCII);
    }
  }

  static DDSpan assertServletRequestSpan() throws InterruptedException {
    try {
      writer.waitForTraces(1);
    } catch (TimeoutException e) {
      fail(
          "No trace reported: expected one 'servlet.request' server span"
              + " (component java-web-servlet) created by the servlet instrumentation,"
              + " got traces="
              + writer);
    }
    assertEquals(1, writer.size(), "trace=" + writer);
    assertEquals(1, writer.get(0).size(), "trace=" + writer);
    DDSpan span = writer.get(0).get(0);
    assertEquals("servlet.request", span.getOperationName().toString(), "trace=" + writer);
    assertEquals("java-web-servlet", String.valueOf(span.getTag("component")), "trace=" + writer);
    assertEquals("server", span.getTag("span.kind"), "trace=" + writer);
    return span;
  }
}
