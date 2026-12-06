package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration.TRACED_WAIT_PARK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import completablefuture.LogicalTaskWaitAndSinkForkedTest.RecordingIntegration;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A task that re-attaches the stored context of its trace's root (a callback such as a Reactive
 * Streams {@code onComplete}) and ends a park from there is the unblocker, not the root: the
 * TaskBlock of the parked task names the task whose thread ran the callback. A callback that runs
 * no task of the trace names no one. Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_ENABLED, value = "true")
@WithConfig(key = PROFILING_DATADOG_PROFILER_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class LogicalTaskReattachedWakeForkedTest extends AbstractInstrumentationTest {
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
  void rootParkedOnAQueueNamesTheTaskWhoseThreadReattachedTheRootContext() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    Thread main = Thread.currentThread();
    underRoot(stored -> {
      executor.submit(() -> {
        awaitWaiting(main);
        pause(20);
        try (ContextScope ignored = ((Context) stored).attach()) {
          queue.add("v");
        }
      });
      assertEquals("v", queue.take());
    });

    long[] park = onlyWait(ROOT);
    assertEquals(2, park[5], "the pool task ended the wait: " + PROFILING.tracedWaits());
    assertEquals(
        1, PROFILING.segmentsOf(2).size(), "the task's segment is not split: " + PROFILING);
    assertEquals(
        1, PROFILING.segmentsOf(ROOT).size(), "no root segment on the pool thread: " + PROFILING);
    assertFalse(PROFILING.idsOn("cpa-pool-1").contains(ROOT), "the pool thread never ran the root");
  }

  @Test
  void taskParkedOnAQueueNamesTheTaskWhoseThreadReattachedTheRootContext() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    underRoot(stored -> {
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
            pause(20);
            try (ContextScope ignored = ((Context) stored).attach()) {
              queue.add("v");
            }
          });
      read.get();
      feed.get();
    });

    long[] park = onlyWait(2);
    assertEquals(
        3, park[5], "the feeder, not the root, ended the wait: " + PROFILING.tracedWaits());
  }

  @Test
  void callbackThatRunsNoTaskOfTheTraceNamesNoUnblocker() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    Thread main = Thread.currentThread();
    underRoot(stored -> {
      Thread callback =
          new Thread(
              () -> {
                awaitWaiting(main);
                pause(20);
                try (ContextScope ignored = ((Context) stored).attach()) {
                  queue.add("v");
                }
              },
              "plain-callback");
      callback.start(); // not instrumented: no task of the trace runs below the context
      queue.take();
      callback.join();
    });

    assertEquals(0, onlyWait(ROOT)[5], "a wake from the root itself links nothing");
  }

  @Test
  void callbackOverATaskOfAnotherTraceNamesNoUnblocker() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    Thread main = Thread.currentThread();
    underRoot(stored -> {
      AtomicReference<AgentSpan> other = new AtomicReference<>();
      AtomicReference<Future<?>> callback = new AtomicReference<>();
      Thread helper =
          new Thread(
              () -> {
                // started off the root's context: a root of its own trace
                AgentSpan span = startSpan("test", "other.root");
                other.set(span);
                try (ContextScope ignored = activateSpan(span)) {
                  callback.set(
                      executor.submit(() -> {
                        awaitWaiting(main);
                        pause(20);
                        try (ContextScope reattached = ((Context) stored).attach()) {
                          queue.add("v");
                        }
                      }));
                }
              },
              "other-trace");
      helper.start();
      helper.join();
      assertEquals("v", queue.take());
      callback.get().get();
      other.get().finish();
    });

    assertEquals(0, onlyWait(ROOT)[5], "a task of another trace is not the root's: " + PROFILING);
  }

  /** The longest park of task {@code taskId}: the one the callback ended. */
  private long[] onlyWait(int taskId) {
    long[] longest = null;
    for (long[] wait : PROFILING.tracedWaits()) {
      if (wait[0] == TRACED_WAIT_PARK
          && wait[4] == taskId
          && (longest == null || wait[1] > longest[1])) {
        longest = wait;
      }
    }
    assertTrue(longest != null, "a park of task " + taskId + ": " + PROFILING);
    return longest;
  }

  /** Runs {@code body} under a root span, handing it the context to store and re-attach later. */
  private void underRoot(Body body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      body.run(Context.current()); // typed Object: test class signatures name no bootstrap class
    }
    PROFILING.awaitSegmentsQuiet();
    root.finish();
  }

  interface Body {
    void run(Object stored) throws Exception;
  }

  private static void awaitWaiting(Thread thread) {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (System.nanoTime() < deadline) {
      if (thread.getState() == Thread.State.WAITING) {
        return;
      }
      pause(1);
    }
    throw new AssertionError("the thread never parked");
  }

  private static void awaitWaiting(AtomicReference<Thread> holder) {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (System.nanoTime() < deadline) {
      Thread thread = holder.get();
      if (thread != null && thread.getState() == Thread.State.WAITING) {
        return;
      }
      pause(1);
    }
    throw new AssertionError("the reader never parked");
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
