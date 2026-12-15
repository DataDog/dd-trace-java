package datadog.trace.instrumentation.servlet5;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.core.DDSpan;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Reproduction for WebLogic 15 (Jakarta Servlet 5) losing {@code servlet.request} server spans.
 *
 * <p>Embedded Tomcat 10 serves a plain {@code jakarta.servlet.http.HttpServlet}. No Tomcat
 * instrumentation is on this module's test classpath, so nothing creates a server span before the
 * servlet runs. That is the WebLogic 15 situation: dd-trace-java has no WebLogic server
 * instrumentation, so only the Jakarta Servlet 5 instrumentation could create the span. It never
 * does, so this test fails today. The javax twin, {@code
 * Servlet3NoServerInstrumentationControlTest}, passes thanks to the Servlet 3 fallback.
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

  @BeforeAll
  static void startTomcat() throws Exception {
    tomcat = new Tomcat();
    tomcat.setBaseDir(baseDir.getAbsolutePath());
    tomcat.setPort(0);
    Context ctx = tomcat.addContext("", baseDir.getAbsolutePath());
    Tomcat.addServlet(ctx, "hello", new HelloServlet());
    ctx.addServletMappingDecoded("/hello", "hello");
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

    assertServletRequestSpan();
  }

  /** Raw socket so no HTTP client instrumentation adds a span of its own. */
  static String get(int port, String path) throws IOException {
    try (Socket socket = new Socket("localhost", port)) {
      OutputStream out = socket.getOutputStream();
      out.write(
          ("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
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

  static void assertServletRequestSpan() throws InterruptedException {
    try {
      writer.waitForTraces(1);
    } catch (TimeoutException e) {
      fail(
          "No trace reported for GET /hello: expected one 'servlet.request' server span"
              + " (component java-web-servlet) created by the servlet instrumentation,"
              + " got traces="
              + writer);
    }
    DDSpan span = writer.get(0).get(0);
    assertEquals("servlet.request", span.getOperationName().toString(), "trace=" + writer);
    assertEquals("java-web-servlet", String.valueOf(span.getTag("component")), "trace=" + writer);
  }
}
