package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A continuation of the JDK HttpClient's {@code sendAsync} future gets an edge from the task that
 * completed the response, stamped before the continuation starts. The agent returns the future
 * through a {@code whenComplete} wrapper, so the JDK runs the continuation ahead of any callback
 * registered after it. Forked: the CPA engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class HttpClientSourceCompletionEdgeForkedTest extends AbstractInstrumentationTest {
  private static final CpaRecorder PROFILING = new CpaRecorder();
  private static final String CONTINUATION_TYPE =
      HttpClientSourceCompletionEdgeForkedTest.class.getName() + "$$Lambda";

  private HttpServer server;
  private HttpClient client;
  private ExecutorService pool;

  @BeforeAll
  static void installCpaTracer() {
    tracer.close();
    writer = new ListWriter();
    CoreTracer coreTracer =
        CoreTracer.builder()
            .writer(writer)
            .idGenerationStrategy(IdGenerationStrategy.fromName("SEQUENTIAL"))
            .strictTraceWrites(true)
            .profilingContextIntegration(PROFILING)
            .build();
    TracerInstaller.forceInstallGlobalTracer(coreTracer);
    tracer = coreTracer;
  }

  @BeforeEach
  void startServerAndClient() throws Exception {
    PROFILING.reset();
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/z",
        exchange -> {
          try {
            Thread.sleep(50);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    client = HttpClient.newHttpClient();
    pool = Executors.newFixedThreadPool(2, r -> new Thread(r, "continuation-pool"));
  }

  @AfterEach
  void stopServerAndClient() {
    server.stop(0);
    client.close();
    pool.shutdownNow();
  }

  @Test
  void thenApplyContinuationGetsTheEdgeFromTheCompleterBeforeItStarts() throws Exception {
    AtomicLong started = new AtomicLong();

    callUnderRoot(sent ->
        sent.thenApply(response -> {
          started.set(System.nanoTime());
          return response;
        }));

    assertOneEdgeIntoTheContinuationBefore(started.get());
  }

  @Test
  void thenApplyAsyncContinuationGetsTheEdgeFromTheCompleterBeforeItIsDispatched()
      throws Exception {
    AtomicLong dispatched = new AtomicLong();
    Executor recording =
        task -> {
          dispatched.compareAndSet(0, System.nanoTime());
          pool.execute(task);
        };

    callUnderRoot(sent -> sent.thenApplyAsync(response -> response, recording));

    assertOneEdgeIntoTheContinuationBefore(dispatched.get());
  }

  private void assertOneEdgeIntoTheContinuationBefore(long before) {
    int continuation = continuationTask();
    int httpRequest = taskOfType("http.request");
    List<CpaRecorder.TimedEdge> edges = PROFILING.edgesInto(continuation, COMPLETE);
    assertEquals(1, edges.size(), "one COMPLETE edge into the continuation: " + edges);
    int from = edges.get(0).from();
    // the bounded client call is a task forked for the request: it carries the response
    boolean fromTheClientCall = !PROFILING.edgesInto(from, FORK).isEmpty();
    assertTrue(
        from == 0 || from == httpRequest || fromTheClientCall,
        "from the thread that completed the response: an untraced one, the http.request task "
            + httpRequest
            + " or the client call task: "
            + edges);
    assertTrue(before != 0, "the continuation was dispatched or started");
    assertTrue(
        edges.get(0).nanos() < before,
        "stamped at the completion of the response, before the continuation: edge "
            + edges.get(0).nanos()
            + " continuation "
            + before);
  }

  private int continuationTask() {
    return taskOfType(CONTINUATION_TYPE);
  }

  private static int taskOfType(String type) {
    for (CpaRecorder.Segment segment : PROFILING.segments()) {
      if (segment.taskType().contains(type)) {
        return segment.taskId();
      }
    }
    throw new AssertionError("no segment of " + type + ": " + PROFILING.segments());
  }

  private void callUnderRoot(
      java.util.function.Function<CompletableFuture<HttpResponse<String>>, CompletableFuture<?>>
          continuation)
      throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/z"))
            .GET()
            .build();
    AgentSpan root = startSpan("test", "root.op");
    CompletableFuture<?> result;
    try (ContextScope ignored = activateSpan(root)) {
      result = continuation.apply(client.sendAsync(request, HttpResponse.BodyHandlers.ofString()));
      result.get(10, TimeUnit.SECONDS);
    }
    awaitContinuationSegment();
    root.finish();
  }

  /** Segments are emitted when the worker scope closes, which can trail the future's completion. */
  private static void awaitContinuationSegment() throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline
        && PROFILING.segments().stream().noneMatch(s -> s.taskType().contains(CONTINUATION_TYPE))) {
      Thread.sleep(20);
    }
  }
}
