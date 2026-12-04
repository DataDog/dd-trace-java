package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A periodic task scheduled from a virtual thread: each run is a CPA task forked from the virtual
 * thread's task. Forked: the CPA engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadPeriodicTickForkedTest extends AbstractInstrumentationTest {
  private static final int TICKS = 3;
  private static final CpaRecorder PROFILING = new CpaRecorder();

  private ScheduledThreadPoolExecutor scheduler;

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
    PROFILING.reset();
    scheduler = new ScheduledThreadPoolExecutor(1);
  }

  @AfterEach
  void stop() {
    scheduler.shutdownNow();
  }

  @Test
  void eachRunOfAPeriodicTaskScheduledByAVirtualThreadIsForkedFromItsTask() throws Exception {
    List<Integer> runs = new CopyOnWriteArrayList<>();
    CountDownLatch ticks = new CountDownLatch(TICKS);
    int[] virtualThreadTask = new int[1];

    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      Thread thread =
          Thread.ofVirtual()
              .start(() -> {
                virtualThreadTask[0] = LogicalTasks.currentTask().id();
                scheduler.scheduleAtFixedRate(
                    () -> {
                      LogicalTask task = LogicalTasks.currentTask();
                      runs.add(task == null ? -1 : task.id());
                      ticks.countDown();
                    },
                    0,
                    10,
                    TimeUnit.MILLISECONDS);
              });
      assertTrue(thread.join(Duration.ofSeconds(10)), "virtual thread did not finish");
      assertTrue(ticks.await(10, TimeUnit.SECONDS), "runs: " + runs);
    }
    root.finish();

    assertNotEquals(1, virtualThreadTask[0], "the virtual thread runs a task of its own");
    for (int i = 0; i < TICKS; i++) {
      int run = runs.get(i);
      assertTrue(run > 1 && run != virtualThreadTask[0], "a task per run, not the root: " + runs);
      assertTrue(
          PROFILING
              .edges(LogicalTaskSink.FORK)
              .contains(new CpaRecorder.Edge(virtualThreadTask[0], run, LogicalTaskSink.FORK)),
          "FORK "
              + virtualThreadTask[0]
              + " -> "
              + run
              + ": "
              + PROFILING.edges(LogicalTaskSink.FORK));
    }
    assertEquals(TICKS, runs.subList(0, TICKS).stream().distinct().count(), "runs: " + runs);
  }
}
