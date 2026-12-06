package datadog.trace.instrumentation.rxjava2;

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
import io.reactivex.Flowable;
import io.reactivex.schedulers.Schedulers;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

/**
 * A Flowable that completes on an executor worker and ends the park of its subscriber's thread: the
 * stored request context that {@code TracingSubscriber} re-attaches on the worker runs inside the
 * worker's task. The TaskBlock of the root's park names that task, and the worker records no root
 * task id or segment. Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_ENABLED, value = "true")
@WithConfig(key = PROFILING_DATADOG_PROFILER_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class RxJava2CpaForkedTest extends AbstractInstrumentationTest {
  private static final int ROOT = 1;
  private static final String WORKER = "cpa-rx-1";
  private static final CpaRecorder PROFILING = new CpaRecorder();

  private ExecutorService workers;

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
  void reset() {
    assertTrue(LogicalTasks.CONFIGURED);
    // an unpark that outlived the previous test would end the first park of this one at once
    LockSupport.unpark(Thread.currentThread());
    LockSupport.parkNanos(1_000_000L);
    PROFILING.reset();
    workers = Executors.newFixedThreadPool(1, r -> new Thread(r, WORKER));
  }

  @AfterEach
  void stopWorkers() {
    workers.shutdownNow();
  }

  @Test
  void rootParkedOnAFlowableNamesTheWorkerThatCompletesIt() throws Exception {
    underRoot(() -> assertEquals("done", subscribeAndAwait(Flowable.range(0, 3), 25)));

    assertWorkerTaskNamedAsUnblocker();
    assertEquals(
        1, PROFILING.segmentsOf(ROOT).size(), "no root segment on the worker: " + PROFILING);
  }

  @Test
  void everySignalOfAFlowableRunsInTheWorkerTask() throws Exception {
    underRoot(() -> assertEquals("done", subscribeAndAwait(Flowable.range(0, 50), 1)));

    assertWorkerTaskNamedAsUnblocker();
    assertEquals(
        1,
        PROFILING.segmentsOf(ROOT).size(),
        "the segments of the root do not grow with the elements: " + PROFILING);
  }

  @Test
  void flowableCompletedInlineOnTheRootThreadRecordsNoWakeAndNoRootSegmentsBeyondItsOwn()
      throws Exception {
    underRoot(() -> {
      LinkedBlockingQueue<Object> done = new LinkedBlockingQueue<>();
      Flowable.range(0, 3).subscribe(new QueueSubscriber(done));
      assertEquals("done", done.poll());
    });

    assertEquals(1, PROFILING.segmentsOf(ROOT).size(), PROFILING.toString());
    for (long[] wait : PROFILING.tracedWaits()) {
      assertFalse(
          wait[0] == TRACED_WAIT_PARK && wait[4] == ROOT && wait[5] != 0,
          "the root parked for nothing and was woken by nobody: " + PROFILING);
    }
  }

  /**
   * Subscribes to {@code source} observed on the worker, with {@code workMillis} of work per
   * element, and parks the calling thread until the subscriber's {@code onComplete} ran there.
   */
  private Object subscribeAndAwait(Flowable<Integer> source, long workMillis) throws Exception {
    LinkedBlockingQueue<Object> done = new LinkedBlockingQueue<>();
    source
        .observeOn(Schedulers.from(workers))
        .map(element -> {
          Thread.sleep(workMillis);
          return element;
        })
        .subscribe(new QueueSubscriber(done));
    return done.take();
  }

  /** The root's last park was ended by a task that ran on the worker thread, never by the root. */
  private void assertWorkerTaskNamedAsUnblocker() {
    List<Integer> workerTasks = PROFILING.idsOnThreadsStartingWith(WORKER);
    assertFalse(workerTasks.isEmpty(), "the worker ran tasks: " + PROFILING);
    assertFalse(
        workerTasks.contains(ROOT),
        "the re-attached root context ran inside the worker task: " + PROFILING);
    long[] park = null;
    for (long[] wait : PROFILING.tracedWaits()) {
      if (wait[0] == TRACED_WAIT_PARK && wait[4] == ROOT) {
        park = wait;
      }
    }
    assertTrue(park != null, "the root parked on the queue: " + PROFILING);
    assertTrue(
        park[5] != 0 && park[5] != ROOT && workerTasks.contains((int) park[5]),
        "the worker's task ended the park: " + PROFILING);
  }

  private void underRoot(ThrowingRunnable body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      body.run();
    }
    Thread.sleep(100);
    root.finish();
  }

  interface ThrowingRunnable {
    void run() throws Exception;
  }

  /** Hands the terminal signal to the queue, from the thread that ran it. */
  static final class QueueSubscriber implements Subscriber<Integer> {
    private final LinkedBlockingQueue<Object> done;

    QueueSubscriber(LinkedBlockingQueue<Object> done) {
      this.done = done;
    }

    @Override
    public void onSubscribe(Subscription subscription) {
      subscription.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(Integer element) {}

    @Override
    public void onError(Throwable error) {
      done.add(error);
    }

    @Override
    public void onComplete() {
      done.add("done");
    }
  }

  /** Records the CPA task ids, segments and TaskBlocks of the test JVM. */
  static final class CpaRecorder extends TestProfilingContextIntegration {
    private final AtomicLong ticks = new AtomicLong();
    private final Map<String, List<Integer>> ids = new ConcurrentHashMap<>();
    private final List<long[]> segments = new ArrayList<>();
    // per traced wait: state, elapsedNanos, blocker, unblockingSpanId, blockedTaskId,
    // unblockingTaskId
    private final List<long[]> tracedWaits = new ArrayList<>();

    private final LogicalTaskSink sink =
        new LogicalTaskSink() {
          @Override
          public long currentTicks() {
            return ticks.incrementAndGet();
          }

          @Override
          public void setCurrentTaskId(int taskId) {
            ids.computeIfAbsent(Thread.currentThread().getName(), k -> new ArrayList<>())
                .add(taskId);
          }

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
            synchronized (CpaRecorder.this) {
              if ((flags & LogicalTaskSink.ANCHOR) == 0) {
                segments.add(new long[] {startTicks, endTicks, taskId, flags});
              }
            }
          }

          @Override
          public void recordLogicalEdge(
              long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {}
        };

    @Override
    public LogicalTaskSink logicalTaskSink() {
      return sink;
    }

    @Override
    public boolean isTracedTaskBlockEnabled() {
      return true;
    }

    @Override
    public boolean recordTracedTaskBlock(
        int state,
        long elapsedNanos,
        long blocker,
        long unblockingSpanId,
        int blockedTaskId,
        int unblockingTaskId) {
      synchronized (this) {
        tracedWaits.add(
            new long[] {
              state, elapsedNanos, blocker, unblockingSpanId, blockedTaskId, unblockingTaskId
            });
      }
      return true;
    }

    synchronized void reset() {
      ids.clear();
      segments.clear();
      tracedWaits.clear();
    }

    synchronized List<long[]> tracedWaits() {
      return new ArrayList<>(tracedWaits);
    }

    synchronized List<long[]> segmentsOf(int taskId) {
      List<long[]> matching = new ArrayList<>();
      for (long[] segment : segments) {
        if (segment[2] == taskId) {
          matching.add(segment);
        }
      }
      return matching;
    }

    List<Integer> idsOnThreadsStartingWith(String prefix) {
      List<Integer> matching = new ArrayList<>();
      for (Map.Entry<String, List<Integer>> entry : ids.entrySet()) {
        if (entry.getKey().startsWith(prefix)) {
          matching.addAll(new ArrayList<>(entry.getValue()));
        }
      }
      return matching;
    }

    @Override
    public synchronized String toString() {
      StringBuilder events = new StringBuilder("ids");
      for (Map.Entry<String, List<Integer>> entry : ids.entrySet()) {
        events.append(' ').append(entry.getKey()).append(entry.getValue());
      }
      events.append(", segments (start, end, task, flags)");
      for (long[] segment : segments) {
        events.append(' ').append(Arrays.toString(segment));
      }
      events.append(", waits (state, nanos, blocker, span, task, unblocker)");
      for (long[] wait : tracedWaits) {
        events.append(' ').append(Arrays.toString(wait));
      }
      return events.toString();
    }
  }
}
