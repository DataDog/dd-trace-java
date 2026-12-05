import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.internals.FutureRecordMetadata;
import org.apache.kafka.clients.producer.internals.ProduceRequestResult;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.utils.Time;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * CPA segments of tasks that block in Kafka client calls: the segment of a task ends while its
 * thread waits in {@code poll} or in the {@code get} of a producer future, so the wait is not the
 * task's own work. Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM. The completion of
 * a producer future by its send's bounded call is covered by the app-kafka ground-truth scenario,
 * as it needs a broker.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class KafkaWaitLogicalTaskForkedTest extends AbstractInstrumentationTest {
  static final long WAIT_MILLIS = 150;
  static final long WORK_MILLIS = 12;
  static final int ROOT = 1;

  private static final RecordingSink sink = new RecordingSink();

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
  void start() {
    assertTrue(LogicalTasks.CONFIGURED);
    sink.reset();
  }

  @Test
  void pollThatWaitsForRecordsSplitsTheTasksSegment() throws Exception {
    Properties props = new Properties();
    // no broker: poll returns no records after its timeout
    props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:1");
    props.put(ConsumerConfig.GROUP_ID_CONFIG, "cpa-group");
    props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
    props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
    try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
      consumer.assign(java.util.Collections.singletonList(new TopicPartition("cpa-topic", 0)));
      long trace =
          underRoot(() -> {
            spin(WORK_MILLIS);
            consumer.poll(Duration.ofMillis(WAIT_MILLIS));
            spin(WORK_MILLIS);
          });

      assertSplitAroundTheWait(trace);
    }
  }

  @Test
  void getOfAnUnfinishedProducerFutureSplitsTheTasksSegment() throws Exception {
    ProduceRequestResult result = new ProduceRequestResult(new TopicPartition("cpa-topic", 0));
    FutureRecordMetadata future = new FutureRecordMetadata(result, 0, -1L, 0, 0, Time.SYSTEM);
    long trace =
        underRoot(() -> {
          spin(WORK_MILLIS);
          Thread acker =
              new Thread(() -> {
                spin(WAIT_MILLIS);
                result.set(0L, -1L, null);
                result.done();
              });
          acker.start();
          future.get();
          acker.join();
          spin(WORK_MILLIS);
        });

    assertSplitAroundTheWait(trace);
  }

  /** The root's segment ends where the thread blocks and restarts after the wait. */
  private void assertSplitAroundTheWait(long trace) {
    List<Seg> root = sink.segmentsOf(trace, ROOT);
    assertTrue(root.size() >= 2, "the root's segment is split around the wait: " + root);
    Seg before = root.get(0);
    Seg after = root.get(root.size() - 1);
    assertTrue(
        after.start - before.end >= MILLISECONDS.toNanos(WAIT_MILLIS - 20),
        "the gap spans the wait: " + root);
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
