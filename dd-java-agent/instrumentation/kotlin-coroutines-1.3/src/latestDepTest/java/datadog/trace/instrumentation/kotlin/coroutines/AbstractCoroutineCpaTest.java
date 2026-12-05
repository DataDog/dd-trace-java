package datadog.trace.instrumentation.kotlin.coroutines;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.TestProfilingContextIntegration;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

/**
 * CPA tasks of coroutines. Concrete tests are forked and enable CPA: {@link
 * LogicalTasks#CONFIGURED} is read once per JVM.
 */
abstract class AbstractCoroutineCpaTest extends AbstractInstrumentationTest {
  static final int ROOT = 1;
  static final byte FORK = LogicalTaskSink.FORK;
  static final byte COMPLETE = LogicalTaskSink.COMPLETE;

  // the tracer installs the engine with this sink
  static final RecordingIntegration PROFILING = new RecordingIntegration();

  ExecutorService executor;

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
  void startPool() {
    assertTrue(LogicalTasks.CONFIGURED);
    PROFILING.reset();
    AtomicInteger threads = new AtomicInteger();
    executor =
        Executors.newFixedThreadPool(
            2, r -> new Thread(r, "cpa-pool-" + threads.incrementAndGet()));
  }

  @AfterEach
  void stopPool() {
    executor.shutdownNow();
  }

  /** Runs {@code body} under a sampled root span (task {@value #ROOT}) and finishes the root. */
  static void underRoot(Runnable body) throws InterruptedException {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      body.run();
    }
    PROFILING.awaitQuiet();
    root.finish();
  }

  /** Returns a body that records the id of the task its thread runs, 0 when it runs none. */
  static Runnable recordTaskInto(AtomicInteger id) {
    return () -> {
      LogicalTask task = LogicalTasks.currentTask();
      id.set(task != null ? task.id() : 0);
    };
  }

  static List<Long> edge(int from, int to, byte kind) {
    List<Long> edge = new ArrayList<>();
    edge.add((long) from);
    edge.add((long) to);
    edge.add((long) kind);
    return edge;
  }

  static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Waits until {@code root}, the thread of a {@code runBlocking}, is parked in its event loop. The
   * loop has no work left then, so every coroutine started before has suspended or finished.
   */
  static void awaitEventLoopParked(Thread root) {
    long deadline = System.nanoTime() + SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Thread.State state = root.getState();
      if ((state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)
          && isInJoinBlocking(root)) {
        return;
      }
      sleep(1);
    }
    throw new AssertionError("the root never parked in its event loop");
  }

  private static boolean isInJoinBlocking(Thread thread) {
    for (StackTraceElement frame : thread.getStackTrace()) {
      if (frame.getMethodName().equals("joinBlocking")) {
        return true;
      }
    }
    return false;
  }

  /** Records the edges and tasks the engine reports, in order. */
  static final class RecordingIntegration extends TestProfilingContextIntegration {
    private final AtomicLong ticks = new AtomicLong();
    private final List<List<Long>> edges = new ArrayList<>();
    private final List<String> taskTypes = new ArrayList<>();
    // per segment: task, start, end, ready (0 when unknown) ticks
    private final List<long[]> segments = new ArrayList<>();
    private volatile long lastEventNanos;

    private final LogicalTaskSink sink =
        new LogicalTaskSink() {
          @Override
          public long currentTicks() {
            return ticks.incrementAndGet();
          }

          @Override
          public void setCurrentTaskId(int taskId) {}

          @Override
          public void recordLogicalTask(
              long localRootSpanId,
              long spanId,
              int taskId,
              String taskType,
              String poolId,
              long readyTicks,
              long startTicks,
              long endTicks,
              byte flags) {
            synchronized (RecordingIntegration.this) {
              if ((flags & LogicalTaskSink.ANCHOR) == 0) {
                taskTypes.add(taskId + " " + taskType);
                boolean known = (flags & LogicalTaskSink.READY_KNOWN) != 0;
                segments.add(new long[] {taskId, startTicks, endTicks, known ? readyTicks : 0});
              }
              lastEventNanos = System.nanoTime();
            }
          }

          @Override
          public void recordLogicalEdge(
              long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
            synchronized (RecordingIntegration.this) {
              edges.add(edge(fromTaskId, toTaskId, kind));
              lastEventNanos = System.nanoTime();
            }
          }
        };

    @Override
    public LogicalTaskSink logicalTaskSink() {
      return sink;
    }

    synchronized void reset() {
      edges.clear();
      taskTypes.clear();
      segments.clear();
    }

    /** Returns the segments of task {@code taskId} by start: start, end, ready (0 if unknown). */
    synchronized List<long[]> segmentsOf(int taskId) {
      List<long[]> matching = new ArrayList<>();
      for (long[] s : segments) {
        if (s[0] == taskId) {
          matching.add(new long[] {s[1], s[2], s[3]});
        }
      }
      matching.sort((a, b) -> Long.compare(a[0], b[0]));
      return matching;
    }

    /** Returns "task type" of every segment recorded, for assertion messages. */
    synchronized String tasks() {
      return taskTypes.toString();
    }

    synchronized List<List<Long>> edges() {
      return new ArrayList<>(edges);
    }

    synchronized List<List<Long>> edgesOfKind(byte kind) {
      List<List<Long>> matching = new ArrayList<>();
      for (List<Long> e : edges) {
        if (e.get(2) == kind) {
          matching.add(e);
        }
      }
      return matching;
    }

    /** Whether some recorded segment belongs to task {@code taskId} of type {@code type}. */
    synchronized boolean ranTask(int taskId, String type) {
      return taskTypes.contains(taskId + " " + type);
    }

    void awaitQuiet() throws InterruptedException {
      Thread.sleep(100);
      long deadline = System.nanoTime() + SECONDS.toNanos(5);
      while (System.nanoTime() < deadline
          && System.nanoTime() - lastEventNanos < SECONDS.toNanos(1) / 5) {
        Thread.sleep(20);
      }
    }
  }
}
