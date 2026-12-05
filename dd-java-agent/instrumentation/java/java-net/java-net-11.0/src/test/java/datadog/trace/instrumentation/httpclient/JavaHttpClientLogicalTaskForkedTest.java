package datadog.trace.instrumentation.httpclient;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.TestProfilingContextIntegration;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * CPA tasks of JDK HttpClient calls: the bounded remote call the client span forks completes the
 * thread that blocks on its response, whether it joins the returned future or calls {@code send}.
 * Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM. The server runs in this JVM
 * untraced, as another service would, and answers after {@link #CALL_MILLIS}.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class JavaHttpClientLogicalTaskForkedTest extends AbstractInstrumentationTest {
  static final long CALL_MILLIS = 80;
  static final long WORK_MILLIS = 12;
  static final int ROOT = 1;

  private static final RecordingSink sink = new RecordingSink();

  private HttpServer server;
  private HttpClient client;

  /** A tracer whose engine has the scope manager's thread hooks bound and records into sink. */
  @BeforeAll
  static void installCpaTracer() {
    tracer.close();
    writer = new ListWriter();
    CoreTracer coreTracer =
        CoreTracer.builder()
            .writer(writer)
            .idGenerationStrategy(IdGenerationStrategy.fromName("SEQUENTIAL"))
            .strictTraceWrites(true)
            .profilingContextIntegration(new SinkIntegration())
            .build();
    TracerInstaller.forceInstallGlobalTracer(coreTracer);
    tracer = coreTracer;
  }

  @BeforeEach
  void start() throws IOException {
    assertTrue(LogicalTasks.CONFIGURED);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newFixedThreadPool(2));
    server.createContext(
        "/",
        exchange -> {
          spin(CALL_MILLIS);
          byte[] body = "ok".getBytes();
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    sink.reset();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  @Test
  void joinOfSendAsyncIsCompletedByTheCall() throws Exception {
    long trace =
        underRoot(() -> {
          spin(WORK_MILLIS);
          send(true);
          spin(WORK_MILLIS);
        });

    assertCallCompletesRootInItsWait(trace);
  }

  @Test
  void blockingSendIsCompletedByTheCall() throws Exception {
    long trace =
        underRoot(() -> {
          spin(WORK_MILLIS);
          send(false);
          spin(WORK_MILLIS);
        });

    assertCallCompletesRootInItsWait(trace);
  }

  @Test
  void stageDependentOnTheResponseIsFedByTheCall() throws Exception {
    long trace =
        underRoot(() -> {
          client
              .sendAsync(request(), HttpResponse.BodyHandlers.ofString())
              .thenApply(response -> {
                spin(WORK_MILLIS);
                return response;
              })
              .join();
        });

    int call = sink.remoteCalls(trace).get(0);
    boolean feedsAStage = false;
    for (List<Long> e : sink.edges(trace)) {
      feedsAStage |=
          e.get(0) == call && e.get(1) != ROOT && e.get(1) != call && e.get(2) == COMPLETE;
    }
    assertTrue(feedsAStage, "the call completes the dependent stage: " + sink.describe(trace));
  }

  @Test
  void sendFromAVirtualThreadIsCompletedByTheCallOnce() throws Exception {
    Assumptions.assumeTrue(Runtime.version().feature() >= 21, "virtual threads");
    long trace = underRootOnVirtualThread(() -> send(false));

    int call = sink.remoteCalls(trace).get(0);
    int completions = 0;
    for (List<Long> e : sink.edges(trace)) {
      if (e.get(0) == call && e.get(2) == COMPLETE) {
        completions++;
      }
    }
    assertEquals(1, completions, "the call wakes its issuer once: " + sink.describe(trace));
  }

  @Test
  void callOfAnUnsampledTraceGetsNoTaskAndNoEdge() throws Exception {
    LogicalTasks sampled = LogicalTasks.active();
    LogicalTasks unsampled = new LogicalTasks(sink, 0.0, 5000, SECONDS.toNanos(60));
    LogicalTasks.install(unsampled);
    try {
      underRoot(() -> send(true));
    } finally {
      LogicalTasks.uninstall(unsampled);
      LogicalTasks.install(sampled);
    }

    assertTrue(sink.typesSeen().isEmpty(), "segments: " + sink.typesSeen());
    assertTrue(sink.allEdges().isEmpty(), "edges: " + sink.allEdges());
  }

  /** The call forked from the root completes it, between its two segments. */
  private void assertCallCompletesRootInItsWait(long trace) {
    List<Integer> calls = sink.remoteCalls(trace);
    assertEquals(1, calls.size(), "one remote call task: " + sink.describe(trace));
    int call = calls.get(0);
    assertTrue(
        sink.typeOf(trace, call).startsWith("remote:java-http-client:bounded:"),
        sink.typeOf(trace, call));
    assertTrue(sink.edges(trace).contains(edge(ROOT, call, FORK)), sink.describe(trace));
    long wake = sink.edgeTime(trace, call, ROOT, COMPLETE);
    assertTrue(wake > 0, "the call completes the root: " + sink.describe(trace));
    assertEquals(
        0,
        sink.edgeTime(trace, 0, ROOT, COMPLETE),
        "no completer without a task competes with the call: " + sink.describe(trace));
    List<Seg> root = sink.segmentsOf(trace, ROOT);
    assertTrue(root.size() >= 2, "the root's segment is split around the wait: " + root);
    Seg before = root.get(0);
    Seg after = root.get(root.size() - 1);
    assertTrue(before.end <= wake && wake <= after.start, "the edge is in the gap: " + root);
    assertTrue(
        after.start - before.end >= MILLISECONDS.toNanos(CALL_MILLIS - 5),
        "the gap spans the server's time: " + root);
  }

  // ---- helpers

  interface Body {
    void run() throws Exception;
  }

  /** Runs {@code body} under a sampled root span and returns the trace id. */
  long underRoot(Body body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      body.run();
    }
    root.finish();
    sink.awaitQuiet();
    return root.getSpanId();
  }

  /** {@link #underRoot} on a virtual thread (JDK 21+): the root span lives on that thread only. */
  long underRootOnVirtualThread(Body body) throws Exception {
    long[] trace = new long[1];
    Throwable[] failure = new Throwable[1];
    Runnable run =
        () -> {
          try {
            trace[0] = underRoot(body);
          } catch (Throwable t) {
            failure[0] = t;
          }
        };
    Thread virtual =
        (Thread) Thread.class.getMethod("startVirtualThread", Runnable.class).invoke(null, run);
    virtual.join();
    if (failure[0] != null) {
      throw new AssertionError("virtual thread failed", failure[0]);
    }
    return trace[0];
  }

  HttpRequest request() {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
        .build();
  }

  void send(boolean async) throws Exception {
    HttpResponse<String> response =
        async
            ? client.sendAsync(request(), HttpResponse.BodyHandlers.ofString()).join()
            : client.send(request(), HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode());
  }

  static void spin(long millis) {
    long end = System.nanoTime() + MILLISECONDS.toNanos(millis);
    while (System.nanoTime() < end) {
      Thread.yield();
    }
  }

  static List<Long> edge(int from, int to, byte kind) {
    List<Long> edge = new ArrayList<>();
    edge.add((long) from);
    edge.add((long) to);
    edge.add((long) kind);
    return edge;
  }

  /** One recorded segment. */
  static final class Seg {
    final int taskId;
    final String type;
    final long start;
    final long end;

    Seg(int taskId, String type, long start, long end) {
      this.taskId = taskId;
      this.type = type;
      this.start = start;
      this.end = end;
    }

    @Override
    public String toString() {
      return taskId + ":" + type + "[" + start + "," + end + "]";
    }
  }

  static final class SinkIntegration extends TestProfilingContextIntegration {
    @Override
    public LogicalTaskSink logicalTaskSink() {
      return sink;
    }
  }

  /** Records segments and edges; the ticks are nanoTime, so gaps are real durations. */
  static final class RecordingSink implements LogicalTaskSink {
    private final AtomicLong last = new AtomicLong();
    private final List<long[]> segments = new ArrayList<>();
    private final List<String> types = new ArrayList<>();
    // localRoot, from, to, kind, time
    private final List<long[]> edges = new ArrayList<>();
    private volatile long lastEventNanos = System.nanoTime();

    @Override
    public long currentTicks() {
      return last.updateAndGet(prev -> Math.max(prev + 1, System.nanoTime()));
    }

    @Override
    public void setCurrentTaskId(int taskId) {}

    @Override
    public synchronized void recordLogicalTask(
        long localRootSpanId,
        long spanId,
        int taskId,
        String taskType,
        String poolId,
        long readyTicks,
        long startTicks,
        long endTicks,
        byte flags) {
      if ((flags & ANCHOR) == 0) {
        segments.add(new long[] {localRootSpanId, taskId, startTicks, endTicks});
        types.add(taskType);
      }
      lastEventNanos = System.nanoTime();
    }

    @Override
    public synchronized void recordLogicalEdge(
        long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
      // the native side stamps the edge at the call
      edges.add(new long[] {localRootSpanId, fromTaskId, toTaskId, kind, currentTicks()});
      lastEventNanos = System.nanoTime();
    }

    synchronized void reset() {
      segments.clear();
      types.clear();
      edges.clear();
    }

    synchronized List<Seg> segmentsOf(long trace, int taskId) {
      List<Seg> out = new ArrayList<>();
      for (int i = 0; i < segments.size(); i++) {
        long[] s = segments.get(i);
        if (s[0] == trace && s[1] == taskId) {
          out.add(new Seg(taskId, types.get(i), s[2], s[3]));
        }
      }
      out.sort((a, b) -> Long.compare(a.start, b.start));
      return out;
    }

    synchronized List<Integer> remoteCalls(long trace) {
      List<Integer> out = new ArrayList<>();
      for (int i = 0; i < segments.size(); i++) {
        long[] s = segments.get(i);
        if (s[0] == trace && types.get(i).startsWith("remote:") && !out.contains((int) s[1])) {
          out.add((int) s[1]);
        }
      }
      return out;
    }

    synchronized String typeOf(long trace, int taskId) {
      for (int i = 0; i < segments.size(); i++) {
        if (segments.get(i)[0] == trace && segments.get(i)[1] == taskId) {
          return types.get(i);
        }
      }
      return "";
    }

    synchronized long edgeTime(long trace, int from, int to, byte kind) {
      for (long[] e : edges) {
        if (e[0] == trace && e[1] == from && e[2] == to && e[3] == kind) {
          return e[4];
        }
      }
      return 0;
    }

    synchronized List<List<Long>> edges(long trace) {
      List<List<Long>> out = new ArrayList<>();
      for (long[] e : edges) {
        if (e[0] == trace) {
          out.add(edge((int) e[1], (int) e[2], (byte) e[3]));
        }
      }
      return out;
    }

    synchronized List<List<Long>> allEdges() {
      List<List<Long>> out = new ArrayList<>();
      for (long[] e : edges) {
        out.add(edge((int) e[1], (int) e[2], (byte) e[3]));
      }
      return out;
    }

    synchronized List<String> typesSeen() {
      return new ArrayList<>(types);
    }

    synchronized String describe(long trace) {
      List<Seg> all = new ArrayList<>();
      for (long[] s : segments) {
        if (s[0] == trace) {
          all.addAll(segmentsOf(trace, (int) s[1]));
        }
      }
      return "segments " + all + " edges " + edges(trace);
    }

    /** Segments are emitted when a scope closes, which can trail the call's return. */
    void awaitQuiet() throws InterruptedException {
      long deadline = System.nanoTime() + SECONDS.toNanos(5);
      while (System.nanoTime() - lastEventNanos < 200_000_000L && System.nanoTime() < deadline) {
        Thread.sleep(50);
      }
    }
  }
}
