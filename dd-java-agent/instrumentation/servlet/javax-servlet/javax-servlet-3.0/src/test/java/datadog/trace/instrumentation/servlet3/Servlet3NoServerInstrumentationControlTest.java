package datadog.trace.instrumentation.servlet3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Control for {@code JakartaServletNoServerInstrumentationTest}: the same plain servlet on embedded
 * Tomcat 8 (javax), with the Tomcat server instrumentation disabled, the way older WebLogic (javax)
 * ran with no server instrumentation. The Servlet 3 advice creates the {@code servlet.request} span
 * itself, so this passes.
 */
@WithConfig(key = "integration.tomcat.enabled", value = "false")
class Servlet3NoServerInstrumentationControlTest extends AbstractInstrumentationTest {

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
    // Tomcat 8.0 (test) has addServletMapping, Tomcat 9 (latestDepTest) addServletMappingDecoded.
    String mapping;
    try {
      Context.class.getMethod("addServletMappingDecoded", String.class, String.class);
      mapping = "addServletMappingDecoded";
    } catch (NoSuchMethodException e) {
      mapping = "addServletMapping";
    }
    Context.class.getMethod(mapping, String.class, String.class).invoke(ctx, "/hello", "hello");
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
  void javaxServletCreatesServerSpanWithoutServerInstrumentation() throws Exception {
    String response = get(port, "/hello");
    assertTrue(response.startsWith("HTTP/1.1 200"), response);

    try {
      writer.waitForTraces(1);
    } catch (TimeoutException e) {
      fail("No trace reported for GET /hello, got traces=" + writer);
    }
    DDSpan span = writer.get(0).get(0);
    assertEquals("servlet.request", span.getOperationName().toString(), "trace=" + writer);
    // java-web-servlet (not tomcat-server) proves the Servlet 3 advice created the span.
    assertEquals("java-web-servlet", String.valueOf(span.getTag("component")), "trace=" + writer);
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
}
