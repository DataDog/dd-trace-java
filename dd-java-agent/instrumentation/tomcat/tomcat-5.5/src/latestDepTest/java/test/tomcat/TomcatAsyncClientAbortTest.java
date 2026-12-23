package test.tomcat;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.DDTags;
import datadog.trace.core.DDSpan;
import datadog.trace.instrumentation.tomcat.TomcatDecorator;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.ReadListener;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * When a client disconnects from an async response, Tomcat sets the status of the committed
 * response to 500. The server span must keep the status that was sent.
 */
class TomcatAsyncClientAbortTest extends AbstractInstrumentationTest {
  private static final int TIMEOUT_MILLIS = 5000;

  private static ScheduledExecutorService eventWriter;
  private static Tomcat tomcat;
  private static int port;

  @BeforeAll
  static void startTomcat() throws Exception {
    eventWriter = Executors.newSingleThreadScheduledExecutor();
    File baseDir = Files.createTempDirectory("tomcat-async-abort").toFile();
    baseDir.deleteOnExit();
    tomcat = new Tomcat();
    tomcat.setBaseDir(baseDir.getAbsolutePath());
    tomcat.setPort(0);
    Context context = tomcat.addContext("", baseDir.getAbsolutePath());
    Tomcat.addServlet(context, "events", new EventsServlet()).setAsyncSupported(true);
    context.addServletMappingDecoded("/events", "events");
    Tomcat.addServlet(context, "listener", new WriteListenerServlet()).setAsyncSupported(true);
    context.addServletMappingDecoded("/listener", "listener");
    Tomcat.addServlet(context, "upload", new UploadServlet()).setAsyncSupported(true);
    context.addServletMappingDecoded("/upload", "upload");
    tomcat.start();
    port = tomcat.getConnector().getLocalPort();
  }

  @AfterAll
  static void stopTomcat() throws Exception {
    if (eventWriter != null) {
      eventWriter.shutdownNow();
    }
    if (tomcat != null) {
      tomcat.stop();
      tomcat.destroy();
    }
  }

  @Test
  void clientAbortKeepsTheSentStatus() throws Exception {
    readFirstEventAndReset("/events");

    assertSentStatusIsKept();
  }

  @Test
  void clientAbortDuringNonBlockingWriteKeepsTheSentStatus() throws Exception {
    readFirstEventAndReset("/listener");

    assertSentStatusIsKept();
  }

  @Test
  void clientAbortDuringNonBlockingReadKeepsTheSentStatus() throws Exception {
    readFirstEventAndReset("/upload");

    assertSentStatusIsKept();
  }

  @Test
  void applicationIoExceptionInWriteListenerIsStillAnError() throws Exception {
    try (Socket socket = connect("/listener?fail=true")) {
      readFirstEvent(socket);
      // the server closes the connection when the listener fails
      while (socket.getInputStream().read() != -1) {}
    }

    writer.waitForTraces(1);
    DDSpan span = writer.get(0).get(0);
    assertEquals(500, span.getHttpStatusCode());
    assertTrue(span.isError());
    assertEquals("disk failure", span.getTag(DDTags.ERROR_MSG));
  }

  private static void assertSentStatusIsKept() throws Exception {
    writer.waitForTraces(1);
    DDSpan span = writer.get(0).get(0);
    assertEquals(200, span.getHttpStatusCode());
    assertFalse(span.isError());
    assertNotNull(span.getTag(DDTags.ERROR_TYPE));
  }

  private static void readFirstEventAndReset(String path) throws IOException {
    try (Socket socket = connect(path)) {
      readFirstEvent(socket);
      // close with a reset, like a browser that leaves the page
      socket.setSoLinger(true, 0);
    }
  }

  private static Socket connect(String path) throws IOException {
    Socket socket = new Socket("localhost", port);
    socket.setSoTimeout(TIMEOUT_MILLIS);
    OutputStream out = socket.getOutputStream();
    // an unfinished upload: only half of the body is sent
    String request =
        path.equals("/upload")
            ? "POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: 10\r\n\r\n12345"
            : "GET " + path + " HTTP/1.1\r\nHost: localhost\r\n\r\n";
    out.write(request.getBytes(US_ASCII));
    out.flush();
    return socket;
  }

  private static void readFirstEvent(Socket socket) throws IOException {
    BufferedReader in =
        new BufferedReader(new InputStreamReader(socket.getInputStream(), ISO_8859_1));
    assertEquals("HTTP/1.1 200", in.readLine().trim());
    String line = in.readLine();
    while (line != null && !line.startsWith("data:")) {
      line = in.readLine();
    }
    assertEquals("data: ping", line);
  }

  @Test
  void onlyIoExceptionsAfterCommitKeepTheSentStatus() {
    assertEquals(200, savedStatus(true, new IOException("Broken pipe")));
    assertNull(savedStatus(true, new IllegalStateException("application failure")));
    assertNull(savedStatus(true, null));
    assertNull(savedStatus(false, new IOException("Broken pipe")));
  }

  private static Object savedStatus(boolean committed, Throwable error) {
    org.apache.coyote.Request request = new org.apache.coyote.Request();
    org.apache.coyote.Response response = new org.apache.coyote.Response();
    response.setRequest(request);
    response.setStatus(200);
    response.setCommitted(committed);
    if (error != null) {
      request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, error);
    }
    response.setStatus(500);
    return request.getAttribute(TomcatDecorator.DD_REAL_STATUS_CODE);
  }

  /** Sends events from a non-container thread until the client is gone, like an SSE endpoint. */
  static final class EventsServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
      resp.setContentType("text/event-stream");
      AsyncContext async = req.startAsync();
      async.setTimeout(0);
      eventWriter.scheduleAtFixedRate(
          () -> {
            try {
              OutputStream out = async.getResponse().getOutputStream();
              out.write("data: ping\n\n".getBytes(US_ASCII));
              out.flush();
            } catch (IOException | IllegalStateException e) {
              throw new IllegalStateException(e); // stops this task
            }
          },
          // after the container thread has left the servlet
          100,
          20,
          TimeUnit.MILLISECONDS);
    }
  }

  /** Sends events with non-blocking writes. With {@code fail}, it fails after the first one. */
  static final class WriteListenerServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
      boolean fail = req.getParameter("fail") != null;
      resp.setContentType("text/event-stream");
      AsyncContext async = req.startAsync();
      async.setTimeout(0);
      ServletOutputStream out = resp.getOutputStream();
      out.setWriteListener(
          new WriteListener() {
            private boolean sent;

            @Override
            public void onWritePossible() throws IOException {
              while (out.isReady()) {
                if (sent && fail) {
                  throw new IOException("disk failure");
                }
                out.write("data: ping\n\n".getBytes(US_ASCII));
                if (out.isReady()) {
                  out.flush();
                }
                sent = true;
              }
            }

            @Override
            public void onError(Throwable t) {}
          });
    }
  }

  /** Sends one event and then reads the request body with non-blocking reads. */
  static final class UploadServlet extends HttpServlet {
    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
      resp.setContentType("text/event-stream");
      AsyncContext async = req.startAsync();
      async.setTimeout(0);
      resp.getOutputStream().write("data: ping\n\n".getBytes(US_ASCII));
      resp.flushBuffer();
      ServletInputStream in = req.getInputStream();
      in.setReadListener(
          new ReadListener() {
            @Override
            public void onDataAvailable() throws IOException {
              byte[] buffer = new byte[16];
              while (in.isReady() && in.read(buffer) != -1) {}
            }

            @Override
            public void onAllDataRead() {
              async.complete();
            }

            @Override
            public void onError(Throwable t) {}
          });
    }
  }
}
