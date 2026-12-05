package datadog.trace.instrumentation.reactor.core;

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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * A Flux that completes on a scheduler worker and ends a {@code block()} of the root: the TaskBlock
 * of the root's park names the worker's task as the one that ended it, and the stored request
 * context that the instrumented {@code onComplete} and context-writing subscribers re-attach on the
 * worker runs inside the worker's task: it records no root task id, segment or edge of its own.
 * Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_ENABLED, value = "true")
@WithConfig(key = PROFILING_DATADOG_PROFILER_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class ReactorCpaForkedTest extends AbstractInstrumentationTest {
  private static final int ROOT = 1;
  private static final String WORKER = "cpa-reactor-1";
  private static final String VIRTUAL = "cpa-vtw-";
  private static final String VIRTUAL_ROOT = "cpa-vtr-";
  private static final CpaRecorder PROFILING = new CpaRecorder();

  private ExecutorService platformWorkers;
  private ExecutorService virtualWorkers;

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
    platformWorkers = Executors.newFixedThreadPool(1, r -> new Thread(r, WORKER));
  }

  @AfterEach
  void stopWorkers() {
    platformWorkers.shutdownNow();
    if (virtualWorkers != null) {
      virtualWorkers.shutdownNow();
    }
  }

  @Test
  void rootBlockedOnAFluxCountNamesTheWorkerThatCompletesIt() throws Exception {
    Scheduler scheduler = Schedulers.fromExecutorService(platformWorkers);

    underRoot(root ->
        assertEquals(
            Long.valueOf(3L),
            Flux.range(0, 3).publishOn(scheduler).map(ReactorCpaForkedTest::slow).count().block()));

    assertWorkerTasksNameTheUnblocker(WORKER);
    assertEquals(
        1, PROFILING.segmentsOf(ROOT).size(), "no root segment on the worker: " + PROFILING);
  }

  @Test
  void everySignalOfAContextWritingPipelineRunsInTheWorkerTask() throws Exception {
    Scheduler scheduler = Schedulers.fromExecutorService(platformWorkers);

    underRoot(root ->
        assertEquals(
            Long.valueOf(50L),
            Flux.range(0, 50)
                .publishOn(scheduler)
                .map(ReactorCpaForkedTest::slowEnd)
                .subscriberContext(context -> context.put("dd.span", root))
                .count()
                .block()));

    assertWorkerTasksNameTheUnblocker(WORKER);
    assertEquals(
        1,
        PROFILING.segmentsOf(ROOT).size(),
        "the segments of the root do not grow with the elements: " + PROFILING);
  }

  @Test
  void rootBlockedOnAFluxCompletedByAVirtualThreadNamesItsTask() throws Exception {
    virtualWorkers = Executors.newCachedThreadPool(virtualThreadFactory(VIRTUAL));
    Scheduler scheduler = Schedulers.fromExecutorService(virtualWorkers);

    underRoot(root ->
        assertEquals(
            Long.valueOf(3L),
            Flux.range(0, 3).publishOn(scheduler).map(ReactorCpaForkedTest::slow).count().block()));

    assertWorkerTasksNameTheUnblocker(VIRTUAL);
  }

  @Test
  void virtualThreadRootBlockedOnAFluxRunsNoRootTaskOnTheWorkers() throws Exception {
    virtualWorkers = Executors.newCachedThreadPool(virtualThreadFactory(VIRTUAL));
    ThreadFactory virtual = virtualThreadFactory(VIRTUAL_ROOT);
    Scheduler scheduler = Schedulers.fromExecutorService(virtualWorkers);
    Throwable[] failure = new Throwable[1];

    Thread root =
        virtual.newThread(() -> {
          try {
            underRoot(span ->
                assertEquals(
                    Long.valueOf(50L),
                    Flux.range(0, 50)
                        .publishOn(scheduler)
                        .map(ReactorCpaForkedTest::slowEnd)
                        .subscriberContext(context -> context.put("dd.span", span))
                        .count()
                        .block()));
          } catch (Throwable t) {
            failure[0] = t;
          }
        });
    root.start();
    root.join(30_000);

    assertEquals(null, failure[0], "the pipeline ran: " + failure[0]);
    assertFalse(PROFILING.idsOnThreadsStartingWith(VIRTUAL).isEmpty(), "workers ran tasks");
    assertFalse(
        PROFILING.idsOnThreadsStartingWith(VIRTUAL).contains(ROOT),
        "the re-attached root context ran inside the worker tasks: " + PROFILING);
  }

  @Test
  void fluxCompletedInlineOnTheRootThreadRecordsNoWakeAndNoRootSegmentsBeyondItsOwn()
      throws Exception {
    underRoot(root -> assertEquals(Long.valueOf(3L), Flux.range(0, 3).count().block()));

    assertEquals(1, PROFILING.segmentsOf(ROOT).size(), PROFILING.toString());
    for (long[] wait : PROFILING.tracedWaits()) {
      assertFalse(
          wait[0] == TRACED_WAIT_PARK && wait[4] == ROOT && wait[5] != 0,
          "the root parked for nothing and was woken by nobody: " + PROFILING);
    }
  }

  /** The root's last park was ended by a task that ran on a worker thread, never by the root. */
  private void assertWorkerTasksNameTheUnblocker(String threadPrefix) {
    List<Integer> workerTasks = PROFILING.idsOnThreadsStartingWith(threadPrefix);
    assertFalse(workerTasks.isEmpty(), "the workers ran tasks: " + PROFILING);
    assertFalse(
        workerTasks.contains(ROOT),
        "the re-attached root context ran inside the worker task: " + PROFILING);
    long[] park = null;
    for (long[] wait : PROFILING.tracedWaits()) {
      if (wait[0] == TRACED_WAIT_PARK && wait[4] == ROOT) {
        park = wait;
      }
    }
    assertTrue(park != null, "the root parked in block(): " + PROFILING);
    assertTrue(
        park[5] != 0 && park[5] != ROOT && workerTasks.contains((int) park[5]),
        "the worker's task ended the park: " + PROFILING);
  }

  // typed Object: test class signatures name no bootstrap class
  private void underRoot(Consumer<Object> body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      body.accept(root);
    }
    Thread.sleep(100);
    root.finish();
  }

  private static Integer slow(Integer element) {
    sleepMillis(25);
    return element;
  }

  /** A few slow elements keep the root parked; the others are fast. */
  private static Integer slowEnd(Integer element) {
    if (element % 25 == 0) {
      sleepMillis(20);
    }
    return element;
  }

  private static void sleepMillis(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** {@code Thread.ofVirtual().name(prefix, 0).factory()}, by reflection: Java 8 sources. */
  private static ThreadFactory virtualThreadFactory(String prefix) {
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
      Class<?> type = Class.forName("java.lang.Thread$Builder");
      builder = type.getMethod("name", String.class, long.class).invoke(builder, prefix, 0L);
      return (ThreadFactory) type.getMethod("factory").invoke(builder);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  /** Records the CPA task ids, segments and TaskBlocks of the test JVM. */
  static final class CpaRecorder extends TestProfilingContextIntegration {
    private final java.util.concurrent.atomic.AtomicLong ticks =
        new java.util.concurrent.atomic.AtomicLong();
    private final Map<String, List<Integer>> ids = new ConcurrentHashMap<>();
    private final List<long[]> segments = new ArrayList<>();
    private final List<long[]> edges = new ArrayList<>();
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
              long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
            synchronized (CpaRecorder.this) {
              edges.add(new long[] {fromTaskId, toTaskId, kind});
            }
          }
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
      edges.clear();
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
        events.append(' ').append(java.util.Arrays.toString(segment));
      }
      events.append(", edges (from, to, kind)");
      for (long[] edge : edges) {
        events.append(' ').append(java.util.Arrays.toString(edge));
      }
      events.append(", waits (state, nanos, blocker, span, task, unblocker)");
      for (long[] wait : tracedWaits) {
        events.append(' ').append(java.util.Arrays.toString(wait));
      }
      return events.toString();
    }
  }
}
