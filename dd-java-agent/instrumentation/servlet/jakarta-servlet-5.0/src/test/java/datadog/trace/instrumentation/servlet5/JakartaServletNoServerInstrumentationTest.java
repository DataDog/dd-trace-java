package datadog.trace.instrumentation.servlet5;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import datadog.appsec.api.blocking.BlockingContentType;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.gateway.BlockResponseFunction;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.DDSpan;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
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
import java.util.concurrent.atomic.AtomicReference;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Embedded Tomcat 10 without Tomcat instrumentation, plus a stub WebLogic class, stands in for
 * WebLogic 15: only {@code WebLogicServletInstrumentation} can create the span.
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

  /** Redispatches from a plain thread, so no tracing context is propagated to the dispatch. */
  public static class DispatchServlet extends HttpServlet {
    static final AtomicReference<AgentSpan> activeOnDispatch = new AtomicReference<>();

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
      if (req.getDispatcherType() == DispatcherType.ASYNC) {
        activeOnDispatch.set(activeSpan());
        resp.setContentType("text/plain");
        resp.getWriter().write("dispatched");
        return;
      }
      AsyncContext async = req.startAsync();
      new Thread(async::dispatch).start();
    }
  }

  /** Dispatches before returning, so the target runs after the original servlet exits. */
  public static class DispatchBeforeReturnServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
      if (req.getDispatcherType() == DispatcherType.ASYNC) {
        resp.setStatus(HttpServletResponse.SC_CREATED);
        resp.setContentType("text/plain");
        resp.getWriter().write("created");
        return;
      }
      req.startAsync().dispatch();
    }
  }

  /** Blocks after request entry, as AppSec does for decisions made inside the application. */
  public static class BlockingServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
      RequestContext requestContext = activeSpan().getRequestContext();
      BlockResponseFunction brf =
          requestContext == null ? null : requestContext.getBlockResponseFunction();
      if (brf == null) {
        resp.getWriter().write("no block response function");
        return;
      }
      brf.tryCommitBlockingResponse(
          requestContext.getTraceSegment(), 403, BlockingContentType.NONE, emptyMap(), null);
    }
  }

  /** Tries to block after the response is committed, which the servlet API cannot undo. */
  public static class CommittedBlockingServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
      resp.setContentType("text/plain");
      resp.getWriter().write("committed;");
      resp.flushBuffer();
      RequestContext requestContext = activeSpan().getRequestContext();
      boolean blocked =
          requestContext
              .getBlockResponseFunction()
              .tryCommitBlockingResponse(
                  requestContext.getTraceSegment(),
                  403,
                  BlockingContentType.NONE,
                  emptyMap(),
                  null);
      resp.getWriter().write("blocked=" + blocked);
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
    Wrapper dispatch = Tomcat.addServlet(ctx, "dispatch", new DispatchServlet());
    dispatch.setAsyncSupported(true);
    ctx.addServletMappingDecoded("/dispatch", "dispatch");
    Wrapper dispatchNow = Tomcat.addServlet(ctx, "dispatch-now", new DispatchBeforeReturnServlet());
    dispatchNow.setAsyncSupported(true);
    ctx.addServletMappingDecoded("/dispatch-now", "dispatch-now");
    Tomcat.addServlet(ctx, "block", new BlockingServlet());
    ctx.addServletMappingDecoded("/block", "block");
    Tomcat.addServlet(ctx, "block-committed", new CommittedBlockingServlet());
    ctx.addServletMappingDecoded("/block-committed", "block-committed");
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

  @Test
  void activatesSpanOnAsyncRedispatch() throws Exception {
    DispatchServlet.activeOnDispatch.set(null);
    String response = get(port, "/dispatch");
    assertTrue(response.endsWith("dispatched"), response);

    DDSpan span = assertServletRequestSpan();
    AgentSpan active = DispatchServlet.activeOnDispatch.get();
    assertNotNull(active, "no active span during the async redispatch");
    assertEquals(span.getSpanId(), active.getSpanId());
  }

  @Test
  void reportsStatusOfDispatchCalledBeforeReturn() throws Exception {
    String response = get(port, "/dispatch-now");
    assertTrue(response.startsWith("HTTP/1.1 201"), response);

    DDSpan span = assertServletRequestSpan();
    assertEquals(201, span.getTag("http.status_code"));
  }

  @Test
  void commitsBlockingResponseRequestedAfterEntry() throws Exception {
    String response = get(port, "/block");
    assertTrue(response.startsWith("HTTP/1.1 403"), response);

    assertServletRequestSpan();
  }

  @Test
  void reportsFailedBlockWhenResponseAlreadyCommitted() throws Exception {
    String response = get(port, "/block-committed");
    assertTrue(response.startsWith("HTTP/1.1 200"), response);
    assertTrue(response.contains("blocked=false"), response);

    assertServletRequestSpan();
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
