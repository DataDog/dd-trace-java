package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import completablefuture.LogicalTaskWaitAndSinkForkedTest.RecordingIntegration;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Each run of a periodic task scheduled from a sampled CPA task is a task of its own, forked from
 * the scheduling task. Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class LogicalTaskPeriodicTickForkedTest extends AbstractInstrumentationTest {
  private static final int ROOT = 1;
  private static final int TICKS = 3;
  private static final RecordingIntegration PROFILING = new RecordingIntegration();

  private ScheduledThreadPoolExecutor scheduler;
  private ExecutorService pool;
  // the CPA task id each run saw, -1 for a run in no task
  private final List<Integer> runs = new CopyOnWriteArrayList<>();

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
  void start() {
    assertTrue(LogicalTasks.CONFIGURED);
    PROFILING.reset();
    AtomicInteger threads = new AtomicInteger();
    scheduler =
        new ScheduledThreadPoolExecutor(
            1, r -> new Thread(r, "cpa-scheduler-" + threads.incrementAndGet()));
    pool = Executors.newSingleThreadExecutor(r -> new Thread(r, "cpa-pool"));
  }

  @AfterEach
  void stop() {
    scheduler.shutdownNow();
    pool.shutdownNow();
  }

  /** Records the CPA task of the run, and releases the latch after {@link #TICKS} runs. */
  private Runnable tick(CountDownLatch ticks) {
    return () -> {
      LogicalTask task = LogicalTasks.currentTask();
      runs.add(task == null ? -1 : task.id());
      ticks.countDown();
    };
  }

  @Test
  void eachRunOfAPeriodicTaskIsATaskForkedFromTheRootThatScheduledIt() throws Exception {
    CountDownLatch ticks = new CountDownLatch(TICKS);

    underRoot(() -> {
      scheduler.scheduleAtFixedRate(tick(ticks), 0, 10, MILLISECONDS);
      assertTrue(ticks.await(10, SECONDS), "runs: " + runs);
    });

    assertEveryRunIsAChildOf(ROOT);
  }

  @Test
  void eachRunOfAFixedDelayTaskIsATaskForkedFromTheTaskThatScheduledIt() throws Exception {
    CountDownLatch ticks = new CountDownLatch(TICKS);
    int[] scheduling = new int[1];

    underRoot(() ->
        pool.submit(
                () -> {
                  scheduling[0] = LogicalTasks.currentTask().id();
                  scheduler.scheduleWithFixedDelay(tick(ticks), 0, 10, MILLISECONDS);
                })
            .get(10, SECONDS));
    assertTrue(ticks.await(10, SECONDS), "runs: " + runs);
    PROFILING.awaitSegmentsQuiet();

    assertNotRoot(scheduling[0]);
    assertEveryRunIsAChildOf(scheduling[0]);
  }

  @Test
  void aPeriodicTaskScheduledOutsideAnyTraceRunsInNoTask() throws Exception {
    CountDownLatch ticks = new CountDownLatch(TICKS);

    scheduler.scheduleAtFixedRate(tick(ticks), 0, 10, MILLISECONDS);
    assertTrue(ticks.await(10, SECONDS));

    assertEquals(listOf(-1, -1, -1), runs.subList(0, TICKS));
    assertEquals(new ArrayList<List<Long>>(), PROFILING.edges());
  }

  @Test
  void runsAfterTheRootFinishedAreNoTasks() throws Exception {
    CountDownLatch first = new CountDownLatch(1);

    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      scheduler.scheduleAtFixedRate(tick(first), 0, 10, MILLISECONDS);
      assertTrue(first.await(10, SECONDS));
    }
    PROFILING.awaitSegmentsQuiet();
    root.finish();
    // a run may be under way at the finish: look at the runs two periods after it
    int finished = runs.size();
    long deadline = System.nanoTime() + SECONDS.toNanos(10);
    while (runs.size() < finished + 3 && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertTrue(runs.size() >= finished + 3, "runs went on: " + runs);
    int forks = PROFILING.edgesOfKind(FORK).size();
    Thread.sleep(100);

    assertEquals(
        forks,
        PROFILING.edgesOfKind(FORK).size(),
        "no task is forked once the root finished: " + PROFILING.edges());
    for (int i = finished + 1; i < runs.size(); i++) {
      assertEquals(-1, runs.get(i).intValue(), "a run after the finish: " + runs);
    }
  }

  private void assertEveryRunIsAChildOf(int parent) throws Exception {
    PROFILING.awaitSegmentsQuiet();
    List<Integer> traced = new ArrayList<>(runs.subList(0, TICKS));
    Set<Integer> distinct = new HashSet<>(traced);
    assertEquals(TICKS, distinct.size(), "a task per run: " + runs);
    for (int task : traced) {
      assertNotRoot(task);
      assertTrue(
          PROFILING.edgesOfKind(FORK).contains(edge(parent, task, FORK)),
          "FORK " + parent + " -> " + task + " in " + PROFILING);
      assertFalse(PROFILING.segmentsOf(task).isEmpty(), "the run recorded a segment: " + task);
      String pool = PROFILING.poolOf(task);
      assertTrue(
          pool != null && pool.startsWith("cpa-scheduler"),
          "ran on the scheduler's thread: " + pool);
    }
  }

  private static void assertNotRoot(int task) {
    assertTrue(task > ROOT, "a task of its own, not the root or none: " + task);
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

  private static List<Long> edge(int from, int to, byte kind) {
    List<Long> edge = new ArrayList<>();
    edge.add((long) from);
    edge.add((long) to);
    edge.add((long) kind);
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
