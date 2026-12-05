package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration.TRACED_WAIT_PARK;
import static datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration.TRACED_WAIT_SLEEP;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import completablefuture.LogicalTaskWaitAndSinkForkedTest.RecordingIntegration;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.TaskBlockHelper;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.List;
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
 * The waits of a sampled task reach the profiler as TaskBlocks that name the waiting task and the
 * task that ended the wait, from the TaskBlock instrumentation of {@code LockSupport} and {@code
 * Thread.sleep}, with CPA's own park hook off ({@code profiling.cpa.park.edges} unset): a reader
 * parked on a queue that another task feeds, a timed poll that times out, a wake from outside the
 * trace or from another trace, a handoff shorter than a millisecond, a sleep. Forked: {@link
 * LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_ENABLED, value = "true")
@WithConfig(key = PROFILING_DATADOG_PROFILER_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class LogicalTaskTracedWaitForkedTest extends AbstractInstrumentationTest {
  private static final int ROOT = 1;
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
    assertFalse(LogicalTasks.PARK_EDGES, "CPA's own park hook is opt-in");
    // an unpark that outlived the previous test would end the first park of this one at once
    LockSupport.unpark(Thread.currentThread());
    LockSupport.parkNanos(1_000_000L);
    PROFILING.reset();
    PROFILING.tracedWaitsEnabled(true);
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
  void rootParkedOnAQueueNamesTheTaskThatFeedsIt() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    underRoot(() -> {
      executor.submit(() -> {
        sleepOutsideTheTest(60);
        queue.add("v");
      });
      assertEquals("v", queue.take());
    });

    long[] park = onlyWait(TRACED_WAIT_PARK);
    assertEquals(ROOT, park[4], "the root waited: " + PROFILING.tracedWaits());
    assertEquals(2, park[5], "the feeder ended the wait: " + PROFILING.tracedWaits());
    assertTrue(park[1] >= MILLISECONDS.toNanos(50), "elapsed " + park[1]);
    assertTrue(park[3] != 0, "the unparker's span is named too");
    // the park hook that splits segments and adds the edge is off: one segment, no COMPLETE edge
    assertEquals(1, PROFILING.segmentsOf(ROOT).size(), PROFILING.toString());
    assertEquals(new ArrayList<List<Long>>(), PROFILING.edgesInto(ROOT), PROFILING.toString());
  }

  @Test
  void taskParkedOnAQueueNamesItselfAndTheTaskThatFeedsIt() throws Exception {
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
            sleepOutsideTheTest(60);
            queue.add("v");
          });
      read.get();
      feed.get();
    });

    long[] park = onlyWait(TRACED_WAIT_PARK, 2); // the root's own get() park is a wait too
    assertEquals(2, park[4], "the reader waited: " + PROFILING.tracedWaits());
    assertEquals(3, park[5], "the feeder ended the wait: " + PROFILING.tracedWaits());
  }

  @Test
  void timedPollThatTimesOutNamesNoUnblocker() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    underRoot(() -> assertNull(queue.poll(80, MILLISECONDS)));

    long[] park = onlyWait(TRACED_WAIT_PARK);
    assertEquals(ROOT, park[4]);
    assertEquals(0, park[5], "nothing sampled ended the park: " + PROFILING.tracedWaits());
    assertEquals(0, park[3]);
  }

  @Test
  void parkWokenByAThreadOutsideTheTraceNamesNoUnblocker() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    underRoot(() -> {
      Thread untraced =
          new Thread(
              () -> {
                sleepOutsideTheTest(60);
                queue.add("v");
              },
              "untraced");
      untraced.start(); // not instrumented: it runs no sampled task
      queue.take();
      untraced.join();
    });

    long[] park = onlyWait(TRACED_WAIT_PARK);
    assertEquals(ROOT, park[4]);
    assertEquals(0, park[5], PROFILING.tracedWaits().toString());
  }

  @Test
  void parkWokenByATaskOfAnotherTraceNamesNoUnblocker() throws Exception {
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
                  // a task of the other trace unparks the root's thread
                  executor.submit(() -> {
                    sleepOutsideTheTest(60);
                    LockSupport.unpark(main);
                  });
                }
              },
              "other-trace");
      helper.start();
      helper.join();
      LockSupport.park(); // woken by the other trace's task, a spurious wake
      ((AgentSpan) other.get()).finish();
    });

    long[] park = onlyWait(TRACED_WAIT_PARK);
    assertEquals(ROOT, park[4]);
    assertEquals(
        0, park[5], "an unparker of another trace must not be linked: " + PROFILING.tracedWaits());
  }

  @Test
  void parkEndedByAHandoffShorterThanAMillisecondIsNotReported() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    Thread main = Thread.currentThread();
    AtomicBoolean feederRunning = new AtomicBoolean();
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
      queue.take();
    });

    assertEquals(0, PROFILING.tracedWaits().size(), "no wait");
  }

  @Test
  void sleepOfASampledTaskIsATimerWaitWithNoUnblocker() throws Exception {
    underRoot(
        () -> TaskBlockHelper.sleep(60)); // the helper the rewritten Thread.sleep call sites run

    long[] sleep = onlyWait(TRACED_WAIT_SLEEP);
    assertEquals(ROOT, sleep[4]);
    assertEquals(0, sleep[5]);
    assertTrue(sleep[1] >= MILLISECONDS.toNanos(50), "elapsed " + sleep[1]);
  }

  @Test
  void waitsAreNotReportedWhenTheProfilerTakesNone() throws Exception {
    PROFILING.tracedWaitsEnabled(false);
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    underRoot(() -> assertNull(queue.poll(80, MILLISECONDS)));

    assertEquals(0, PROFILING.tracedWaits().size(), PROFILING.tracedWaits().toString());
  }

  private long[] onlyWait(int state) {
    return onlyWait(state, 0);
  }

  /** The one wait of {@code state}, of task {@code taskId} when it is not 0. */
  private long[] onlyWait(int state, int taskId) {
    List<long[]> matching = new ArrayList<>();
    for (long[] wait : PROFILING.tracedWaits()) {
      if (wait[0] == state && (taskId == 0 || wait[4] == taskId)) {
        matching.add(wait);
      }
    }
    assertEquals(1, matching.size(), "one wait of state " + state + " expected: " + PROFILING);
    return matching.get(0);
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

  private static void awaitWaiting(AtomicReference<Thread> holder) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (System.nanoTime() < deadline) {
      Thread t = holder.get();
      if (t != null && t.getState() == Thread.State.WAITING) {
        return;
      }
      Thread.sleep(1);
    }
    throw new AssertionError("the reader never parked");
  }

  /** Thread.sleep from a class the thread-sleep instrumentation rewrites when it loads. */
  private static void sleepOutsideTheTest(long millis) {
    Sleeper.sleep(millis);
  }

  static final class Sleeper {
    static void sleep(long millis) {
      try {
        Thread.sleep(millis);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
