package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration.TRACED_WAIT_PARK;
import static datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration.TRACED_WAIT_SLEEP;
import static datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration.UNBLOCKED_OUTSIDE_TRACE;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeoutException;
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
 * trace or from another trace, a handoff shorter than a millisecond, a sleep, and a pool worker
 * (platform or virtual) that the root woke from idle before its task waited. Forked: {@link
 * LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_ENABLED, value = "true")
@WithConfig(key = PROFILING_DATADOG_PROFILER_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class LogicalTaskTracedWaitForkedTest extends AbstractInstrumentationTest {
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
  void parkWokenByAThreadOutsideTheTraceIsMarkedOutsideTheTrace() throws Exception {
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
    assertEquals(UNBLOCKED_OUTSIDE_TRACE, park[5], PROFILING.tracedWaits().toString());
  }

  @Test
  void parkWokenByATaskOfAnotherTraceIsMarkedOutsideTheTrace() throws Exception {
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
        UNBLOCKED_OUTSIDE_TRACE,
        park[5],
        "an unparker of another trace is outside this trace, not linked: "
            + PROFILING.tracedWaits());
  }

  @Test
  void timedPollOfAWorkerTheRootWokeFromIdleNamesNoUnblocker() throws Exception {
    timedPollOfAWorkerTheRootWokeFromIdle(r -> new Thread(r, "cpa-single"));
  }

  @Test
  void timedPollOfAVirtualWorkerTheRootWokeFromIdleNamesNoUnblocker() throws Exception {
    timedPollOfAWorkerTheRootWokeFromIdle(virtualThreadFactory());
  }

  /** The root's submit unparks the idle worker, whose untraced park reports nothing. */
  private void timedPollOfAWorkerTheRootWokeFromIdle(ThreadFactory factory) throws Exception {
    ExecutorService single = idleSingleWorker(factory);
    PROFILING.setUnparkAttributionEnabled(false); // the default: owned TaskBlock producers off
    try {
      LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
      underRoot(() -> assertNull(single.submit(() -> queue.poll(80, MILLISECONDS)).get()));
    } finally {
      single.shutdownNow();
      PROFILING.setUnparkAttributionEnabled(true);
    }

    long[] poll = onlyWait(TRACED_WAIT_PARK, 2);
    assertTrue(poll[1] >= MILLISECONDS.toNanos(70), "the poll timed out: " + poll[1]);
    assertEquals(0, poll[5], "the root's earlier unpark did not end it: " + PROFILING);
  }

  @Test
  void parkOfAWorkerTheRootWokeEndedByAnUntracedThreadIsMarkedOutsideTheTrace() throws Exception {
    parkOfAWorkerTheRootWokeEndedByAnUntracedThread(r -> new Thread(r, "cpa-single"));
  }

  @Test
  void parkOfAVirtualWorkerTheRootWokeEndedByAnUntracedThreadIsMarkedOutsideTheTrace()
      throws Exception {
    parkOfAWorkerTheRootWokeEndedByAnUntracedThread(virtualThreadFactory());
  }

  private void parkOfAWorkerTheRootWokeEndedByAnUntracedThread(ThreadFactory factory)
      throws Exception {
    ExecutorService single = idleSingleWorker(factory);
    PROFILING.setUnparkAttributionEnabled(false); // the default: owned TaskBlock producers off
    try {
      LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
      underRoot(() -> {
        Future<String> read = single.submit(queue::take);
        // not instrumented, so it runs no sampled task: an event loop or I/O thread
        Thread loop =
            new Thread(
                () -> {
                  sleepOutsideTheTest(60);
                  queue.add("v");
                },
                "event-loop");
        loop.start();
        assertEquals("v", read.get());
        loop.join();
      });
    } finally {
      single.shutdownNow();
      PROFILING.setUnparkAttributionEnabled(true);
    }

    long[] take = onlyWait(TRACED_WAIT_PARK, 2);
    assertTrue(take[1] >= MILLISECONDS.toNanos(50), "elapsed " + take[1]);
    assertEquals(UNBLOCKED_OUTSIDE_TRACE, take[5], "the untraced thread ended it: " + PROFILING);
  }

  @Test
  void blockingGetOnAFutureALibraryThreadCompletesIsMarkedOutsideTheTrace() throws Exception {
    blockingGetOnALibraryFuture(r -> new Thread(r, "cpa-single"), false);
  }

  @Test
  void blockingGetOfAVirtualCallerOnAFutureALibraryThreadCompletesIsMarkedOutsideTheTrace()
      throws Exception {
    blockingGetOnALibraryFuture(virtualThreadFactory(), false);
  }

  @Test
  void timedGetThatTimesOutNamesNoUnblocker() throws Exception {
    blockingGetOnALibraryFuture(r -> new Thread(r, "cpa-single"), true);
  }

  @Test
  void timedGetOfAVirtualCallerThatTimesOutNamesNoUnblocker() throws Exception {
    blockingGetOnALibraryFuture(virtualThreadFactory(), true);
  }

  /**
   * The caller runs on {@code factory}'s worker, a library thread (no sampled task) completes the
   * future 150 ms after the get started, and the get either waits for it or gives up after 30 ms.
   */
  private void blockingGetOnALibraryFuture(ThreadFactory factory, boolean timesOut)
      throws Exception {
    ExecutorService caller = idleSingleWorker(factory);
    PROFILING.setUnparkAttributionEnabled(false); // the default: owned TaskBlock producers off
    try {
      CompletableFuture<String> reply = new CompletableFuture<>();
      CountDownLatch getStarted = new CountDownLatch(1);
      underRoot(() -> {
        Future<?> get =
            caller.submit(() -> {
              try {
                getStarted.countDown();
                return timesOut ? reply.get(30, MILLISECONDS) : reply.get();
              } catch (TimeoutException e) {
                return "timeout";
              }
            });
        Thread library =
            new Thread(
                () -> {
                  try {
                    getStarted.await(); // a slow worker start must not shorten the wait
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  sleepOutsideTheTest(150);
                  reply.complete("done");
                },
                "library-poller");
        library.start();
        assertEquals(timesOut ? "timeout" : "done", get.get());
        library.join();
      });
    } finally {
      caller.shutdownNow();
      PROFILING.setUnparkAttributionEnabled(true);
    }

    long[] get = onlyWait(TRACED_WAIT_PARK, 2);
    assertTrue(get[1] >= MILLISECONDS.toNanos(timesOut ? 25 : 90), "elapsed " + get[1]);
    assertEquals(
        timesOut ? 0 : UNBLOCKED_OUTSIDE_TRACE,
        get[5],
        (timesOut ? "nothing unparked a timed out get: " : "the library thread ended it: ")
            + PROFILING);
  }

  @Test
  void parkEndedByAHandoffShorterThanAMillisecondIsNotReported() throws Exception {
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

      assertEquals(0, PROFILING.tracedWaits().size(), "no wait");
      return;
    }
    fail("no handoff under a millisecond in " + MAX_HANDOFF_ATTEMPTS + " attempts");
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

  /** A pool of one worker, parked idle in its queue outside any trace. */
  private static ExecutorService idleSingleWorker(ThreadFactory factory) throws Exception {
    ExecutorService single =
        new ThreadPoolExecutor(1, 1, 0L, MILLISECONDS, new LinkedBlockingQueue<>(), factory);
    AtomicReference<Thread> worker = new AtomicReference<>();
    single.submit(() -> worker.set(Thread.currentThread())).get();
    awaitWaiting(worker);
    return single;
  }

  /** {@code Thread.ofVirtual().factory()}, by reflection: this module compiles for Java 8. */
  private static ThreadFactory virtualThreadFactory() {
    Object builder;
    try {
      builder = Thread.class.getMethod("ofVirtual").invoke(null);
    } catch (NoSuchMethodException e) {
      assumeTrue(false, "virtual threads need JDK 21+");
      return null;
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
    try {
      return (ThreadFactory)
          Class.forName("java.lang.Thread$Builder").getMethod("factory").invoke(builder);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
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
