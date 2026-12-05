package datadog.trace.instrumentation.okhttp3;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * CPA remote call tasks of OkHttp calls, forked by the generic client decorator hook. Forked:
 * {@link LogicalTasks#CONFIGURED} is read once per JVM. The server runs in this JVM untraced, as
 * another service would, and answers after {@link #CALL_MILLIS}.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class OkHttpLogicalTaskForkedTest extends AbstractInstrumentationTest {
  static final long CALL_MILLIS = 80;
  static final long WORK_MILLIS = 12;
  static final int ROOT = 1;

  private static final RecordingSink sink = new RecordingSink();

  private HttpServer server;
  private OkHttpClient client;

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
    client = new OkHttpClient();
    sink.reset();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  @Test
  void syncCallForksABoundedRemoteCallFromTheCaller() throws Exception {
    long trace = underRoot(this::call);

    List<Integer> calls = sink.remoteCalls(trace);
    assertEquals(1, calls.size(), "one remote call task: " + sink.describe(trace));
    String type = sink.typeOf(trace, calls.get(0));
    assertTrue(type.startsWith("remote:okhttp:bounded:"), "a bounded call type: " + type);
    assertTrue(sink.edges(trace).contains(edge(ROOT, calls.get(0), FORK)), sink.describe(trace));
  }

  @Test
  void callersWaitIsTheCallsWindowAndLaterWorkStaysActive() throws Exception {
    long trace =
        underRoot(() -> {
          spin(WORK_MILLIS);
          call();
          spin(WORK_MILLIS);
        });

    int callId = sink.remoteCalls(trace).get(0);
    List<Seg> root = sink.segmentsOf(trace, ROOT);
    assertEquals(2, root.size(), "the root's segment is split around the call: " + root);
    long wake = sink.edgeTime(trace, callId, ROOT, COMPLETE);
    assertTrue(wake > 0, "the call completes the root: " + sink.describe(trace));
    long gap = root.get(1).start - root.get(0).end;
    assertTrue(
        gap >= MILLISECONDS.toNanos(CALL_MILLIS - 5),
        "the gap spans the server's time, got " + gap + " ns: " + root);
    assertTrue(root.get(0).end <= wake && wake <= root.get(1).start, "the edge is in the gap");
    assertTrue(
        root.get(0).end - root.get(0).start >= MILLISECONDS.toNanos(WORK_MILLIS - 3)
            && root.get(1).end - root.get(1).start >= MILLISECONDS.toNanos(WORK_MILLIS - 3),
        "the work around the call stays active, none moved into the call: " + root);
    assertTrue(
        gap <= MILLISECONDS.toNanos(CALL_MILLIS + 40),
        "the window is bounded by the client span, got " + gap + " ns");
  }

  @Test
  void callWindowFromTheForkToTheCompletionSpansTheServersTime() throws Exception {
    long trace = underRoot(this::call);

    int callId = sink.remoteCalls(trace).get(0);
    long fork = sink.edgeTime(trace, ROOT, callId, FORK);
    long complete = sink.edgeTime(trace, callId, ROOT, COMPLETE);
    assertTrue(fork > 0 && complete > 0, sink.describe(trace));
    assertTrue(
        complete - fork >= MILLISECONDS.toNanos(CALL_MILLIS - 5),
        "the FORK is stamped at the call's start, not when it closes: window "
            + (complete - fork)
            + " ns, "
            + sink.describe(trace));
  }

  @Test
  void callOfAnUnsampledTraceGetsNoTask() throws Exception {
    LogicalTasks sampled = LogicalTasks.active();
    LogicalTasks unsampled = new LogicalTasks(sink, 0.0, 5000, SECONDS.toNanos(60));
    LogicalTasks.install(unsampled);
    try {
      underRoot(this::call);
    } finally {
      LogicalTasks.uninstall(unsampled);
      LogicalTasks.install(sampled);
    }

    assertTrue(sink.typesSeen().isEmpty(), "segments: " + sink.typesSeen());
    assertTrue(sink.allEdges().isEmpty(), "edges: " + sink.allEdges());
  }

  @Test
  void asyncCallDoesNotSplitTheThreadThatEnqueuedIt() throws Exception {
    long trace = underRoot(this::enqueueAndWait);

    assertEquals(1, sink.remoteCalls(trace).size(), sink.describe(trace));
    int callId = sink.remoteCalls(trace).get(0);
    assertEquals(
        1,
        sink.segmentsOf(trace, ROOT).size(),
        "enqueuing ends no segment: " + sink.describe(trace));
    for (List<Long> e : sink.edges(trace)) {
      assertFalse(
          e.get(0) == callId && e.get(1) == ROOT && e.get(2) == COMPLETE,
          "the call completes the task that ran it, not the root: " + sink.describe(trace));
    }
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

  void call() throws IOException {
    Request request =
        new Request.Builder().url("http://127.0.0.1:" + server.getAddress().getPort()).build();
    Response response = client.newCall(request).execute();
    assertEquals(200, response.code());
    response.body().close();
  }

  void enqueueAndWait() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    Request request =
        new Request.Builder().url("http://127.0.0.1:" + server.getAddress().getPort()).build();
    client
        .newCall(request)
        .enqueue(
            new Callback() {
              @Override
              public void onFailure(Call call, IOException e) {
                done.countDown();
              }

              @Override
              public void onResponse(Call call, Response response) {
                response.body().close();
                done.countDown();
              }
            });
    assertTrue(done.await(10, SECONDS));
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
    public boolean supportsEdgeTicks() {
      return true;
    }

    @Override
    public synchronized void recordLogicalEdge(
        long localRootSpanId, int fromTaskId, int toTaskId, byte kind, long edgeTicks) {
      edges.add(new long[] {localRootSpanId, fromTaskId, toTaskId, kind, edgeTicks});
      lastEventNanos = System.nanoTime();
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
