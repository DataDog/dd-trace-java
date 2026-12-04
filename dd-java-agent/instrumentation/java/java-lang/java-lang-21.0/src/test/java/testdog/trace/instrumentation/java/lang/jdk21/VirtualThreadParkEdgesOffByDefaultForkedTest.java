package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import testdog.trace.instrumentation.java.lang.jdk21.VirtualThreadLogicalTaskForkedTest.RecordingIntegration;

/**
 * Without {@code profiling.cpa.park.edges}, a virtual thread that remounts after parking on a queue
 * that another sampled virtual thread feeds gets no wake edge. Forked: the CPA engine is configured
 * once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadParkEdgesOffByDefaultForkedTest extends AbstractInstrumentationTest {
  private static final RecordingIntegration PROFILING = new RecordingIntegration();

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

  @Test
  void virtualThreadParkGetsNoWakeEdgeByDefault() throws Exception {
    assertTrue(LogicalTasks.CONFIGURED);
    assertFalse(LogicalTasks.PARK_EDGES, "park edges are opt-in");
    PROFILING.reset();
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      Thread reader = Thread.ofVirtual().name("cpa-reader").start(() -> take(queue));
      awaitWaiting(reader);
      Thread feeder =
          Thread.ofVirtual()
              .name("cpa-feeder")
              .start(() -> {
                sleep(40);
                queue.add("v");
              });
      assertTrue(reader.join(Duration.ofSeconds(10)), "reader did not finish");
      assertTrue(feeder.join(Duration.ofSeconds(10)), "feeder did not finish");
    }
    root.finish();

    assertTrue(PROFILING.segmentsOf(2) >= 2, "the reader parked and remounted");
    for (List<Long> edge : PROFILING.edges()) {
      assertTrue(
          edge.get(1) != 2 || edge.get(2) == LogicalTaskSink.FORK,
          "no wake edge into the reader: " + PROFILING.edges());
    }
  }

  private static void take(LinkedBlockingQueue<String> queue) {
    try {
      queue.take();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void awaitWaiting(Thread thread) {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      if (thread.getState() == Thread.State.WAITING) {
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
}
