package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_PARK_EDGES;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import completablefuture.LogicalTaskWaitAndSinkForkedTest.RecordingIntegration;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A sampled task that wakes from a park gets its edge from the sampled task that unparked it: a
 * reader of a {@code BlockingQueue} from the task that feeds it. A park that nothing sampled ends
 * (timeout, a thread outside the trace, another trace, a handoff shorter than a millisecond) gets
 * none. Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = PROFILING_CPA_PARK_EDGES, value = "true")
class LogicalTaskUnparkEdgeForkedTest extends AbstractInstrumentationTest {
  private static final int ROOT = 1;
  private static final int MAX_HANDOFF_ATTEMPTS = 200;
  private static final RecordingIntegration PROFILING = new RecordingIntegration();

  private ExecutorService executor;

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
            3, r -> new Thread(r, "cpa-pool-" + threads.incrementAndGet()));
  }

  @AfterEach
  void stopPool() {
    executor.shutdownNow();
  }

  @Test
  void rootParkedOnAQueueGetsTheEdgeFromTheTaskThatFeedsIt() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    underRoot(() -> {
      executor.submit(() -> {
        sleep(60);
        queue.add("v");
      });
      assertEquals("v", queue.take());
    });

    assertEquals(listOf(edge(2, ROOT)), PROFILING.edgesOfKind(COMPLETE), PROFILING.toString());
    List<long[]> segments = PROFILING.segmentsOf(ROOT);
    assertTrue(segments.size() >= 2, "the root's segment is split around its park: " + PROFILING);
    long edgeTicks = PROFILING.edgeTicks(2, ROOT);
    assertTrue(
        segments.get(0)[1] <= edgeTicks && edgeTicks < segments.get(1)[0],
        "the edge lies in the gap between the segments: " + PROFILING);
  }

  @Test
  void taskParkedOnAQueueGetsTheEdgeFromTheTaskThatFeedsIt() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    underRoot(() -> {
      AtomicReference<Thread> reader = new AtomicReference<>();
      Future<?> read =
          executor.submit(() -> {
            reader.set(Thread.currentThread());
            queue.take();
            return null;
          });
      awaitWaiting(reader);
      Future<?> feed =
          executor.submit(() -> {
            sleep(60);
            queue.add("v");
          });
      read.get();
      feed.get();
    });

    List<List<Long>> toReader = PROFILING.edgesInto(2);
    assertEquals(1, count(toReader, edge(3, 2)), "feeder -> reader once: " + PROFILING);
    assertTrue(PROFILING.segmentsOf(2).size() >= 2, "the reader's segment is split: " + PROFILING);
  }

  @Test
  void timedPollThatTimesOutGetsNoEdgeAndKeepsItsSegment() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    underRoot(() -> assertNull(queue.poll(80, MILLISECONDS)));

    assertEquals(
        new ArrayList<List<Long>>(), PROFILING.edgesOfKind(COMPLETE), PROFILING.toString());
    assertEquals(1, PROFILING.segmentsOf(ROOT).size(), "no gap invented: " + PROFILING);
  }

  @Test
  void parkWokenByAThreadOutsideTheTraceGetsNoEdge() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    underRoot(() -> {
      Thread untraced =
          new Thread(
              () -> {
                sleep(60);
                queue.add("v");
              },
              "untraced");
      untraced.start(); // not instrumented: it runs no sampled task
      queue.take();
      untraced.join();
    });

    assertEquals(
        new ArrayList<List<Long>>(), PROFILING.edgesOfKind(COMPLETE), PROFILING.toString());
    assertEquals(1, PROFILING.segmentsOf(ROOT).size());
  }

  @Test
  void parkWokenByATaskOfAnotherTraceGetsNoEdge() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    Thread main = Thread.currentThread();
    // typed Object: test class signatures must not name bootstrap classes
    AtomicReference<Object> other = new AtomicReference<>();
    underRoot(() -> {
      Thread helper =
          new Thread(
              () -> {
                AgentSpan span = startSpan("test", "other.root");
                other.set(span);
                try (ContextScope ignored = activateSpan(span)) {
                  // a task of the other trace unparks the root's thread, a spurious wake
                  executor.submit(() -> {
                    sleep(60);
                    LockSupport.unpark(main);
                  });
                }
              },
              "other-trace");
      helper.start();
      helper.join();
      Thread feeder =
          new Thread(
              () -> {
                sleep(150);
                queue.add("v");
              },
              "untraced-feeder");
      feeder.start();
      queue.take();
      feeder.join();
      ((AgentSpan) other.get()).finish();
    });

    assertEquals(
        new ArrayList<List<Long>>(), PROFILING.edgesOfKind(COMPLETE), PROFILING.toString());
  }

  @Test
  void parkEndedByAHandoffShorterThanAMillisecondGetsNoEdge() throws Exception {
    // A descheduled feeder can stretch the park past a millisecond, where a report or an edge is
    // right. The take() window contains the park, so a take under a millisecond proves a shorter
    // park; the other attempts are discarded, and the test fails when none was reached.
    for (int attempt = 0; attempt < MAX_HANDOFF_ATTEMPTS; attempt++) {
      PROFILING.reset();
      LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
      Thread main = Thread.currentThread();
      AtomicBoolean feederRunning = new AtomicBoolean();
      long[] takeNanos = new long[1];
      underRoot(() -> {
        executor.submit(() -> {
          feederRunning.set(true);
          while (main.getState() != Thread.State.WAITING) {
            Thread.yield();
          }
          queue.add("v"); // right after the root parked
        });
        while (!feederRunning.get()) {
          Thread.yield(); // the feeder is up before the root parks, so the park ends at once
        }
        long start = System.nanoTime();
        queue.take();
        takeNanos[0] = System.nanoTime() - start;
      });
      if (takeNanos[0] >= MILLISECONDS.toNanos(1)) {
        continue;
      }

      assertEquals(
          new ArrayList<List<Long>>(), PROFILING.edgesOfKind(COMPLETE), PROFILING.toString());
      assertEquals(1, PROFILING.segmentsOf(ROOT).size(), "no split for a handoff: " + PROFILING);
      return;
    }
    fail("no handoff under a millisecond in " + MAX_HANDOFF_ATTEMPTS + " attempts");
  }

  @Test
  void parkUnparkedByAThreadThatEntersTheTraceJustBeforeGetsTheEdgeFromItsTask() throws Exception {
    AtomicBoolean woken = new AtomicBoolean();
    AtomicReference<Thread> reader = new AtomicReference<>();
    underRoot(() -> {
      // typed Object: test class signatures must not name bootstrap classes
      Object root = activeSpan();
      Future<?> read = executor.submit(() -> parkUntil(woken, reader));
      awaitWaiting(reader);
      Thread feeder =
          new Thread(
              () -> {
                // the root's task runs on this thread only inside the scope, around the unpark
                try (ContextScope ignored = activateSpan((AgentSpan) root)) {
                  woken.set(true);
                  LockSupport.unpark(reader.get());
                }
              },
              "enters-then-unparks");
      feeder.start();
      read.get();
      feeder.join();
    });

    assertEquals(1, count(PROFILING.edgesInto(2), edge(ROOT, 2)), PROFILING.toString());
  }

  @Test
  void parkUnparkedByAThreadThatEntersTheTraceJustAfterGetsNoEdge() throws Exception {
    AtomicBoolean woken = new AtomicBoolean();
    AtomicReference<Thread> reader = new AtomicReference<>();
    underRoot(() -> {
      // typed Object: test class signatures must not name bootstrap classes
      Object root = activeSpan();
      CountDownLatch woke = new CountDownLatch(1);
      Future<?> read =
          executor.submit(() -> {
            parkUntil(woken, reader);
            woke.countDown();
          });
      awaitWaiting(reader);
      Thread feeder =
          new Thread(
              () -> {
                woken.set(true);
                LockSupport.unpark(reader.get()); // this thread runs no task yet
                try {
                  assertTrue(woke.await(10, SECONDS), "the reader left its park");
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                try (ContextScope ignored = activateSpan((AgentSpan) root)) {
                  sleep(1);
                }
              },
              "unparks-then-enters");
      feeder.start();
      read.get();
      feeder.join();
    });

    // the root's wait on the reader's future still gets its own edge: only the reader's park has
    // none
    for (List<Long> edge : PROFILING.edgesInto(2)) {
      assertTrue(edge.get(2) != COMPLETE, "no wake edge into the reader: " + PROFILING);
    }
  }

  private static void parkUntil(AtomicBoolean woken, AtomicReference<Thread> reader) {
    reader.set(Thread.currentThread());
    while (!woken.get()) {
      LockSupport.park(woken);
    }
  }

  private void underRoot(Body body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      body.run();
    }
    PROFILING.awaitSegmentsQuiet();
    root.finish();
  }

  interface Body {
    void run() throws Exception;
  }

  private static void awaitWaiting(AtomicReference<Thread> holder) {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (System.nanoTime() < deadline) {
      Thread t = holder.get();
      if (t != null && t.getState() == Thread.State.WAITING) {
        return;
      }
      sleep(1);
    }
    throw new AssertionError("the reader never parked");
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static int count(List<List<Long>> edges, List<Long> edge) {
    int n = 0;
    for (List<Long> e : edges) {
      if (e.get(0).equals(edge.get(0)) && e.get(1).equals(edge.get(1)) && e.get(2) == COMPLETE) {
        n++;
      }
    }
    return n;
  }

  private static List<Long> edge(int from, int to) {
    List<Long> edge = new ArrayList<>();
    edge.add((long) from);
    edge.add((long) to);
    edge.add((long) COMPLETE);
    return edge;
  }

  @SafeVarargs
  private static <T> List<T> listOf(T... items) {
    List<T> out = new ArrayList<>();
    for (T item : items) {
      out.add(item);
    }
    return out;
  }
}
