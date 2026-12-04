package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import completablefuture.LogicalTaskWaitAndSinkForkedTest.RecordingIntegration;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.instrumentation.java.concurrent.LockSupportInstrumentation;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Without {@code profiling.cpa.park.edges}, CPA leaves {@code LockSupport} alone: a root parked on
 * a queue that a sampled task feeds gets no wake edge and keeps one segment. Forked: {@link
 * LogicalTasks#PARK_EDGES} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class LogicalTaskParkEdgesOffByDefaultForkedTest extends AbstractInstrumentationTest {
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
    PROFILING.reset();
    executor = Executors.newSingleThreadExecutor();
  }

  @AfterEach
  void stopPool() {
    executor.shutdownNow();
  }

  @Test
  void parkHookIsNotInstalledByDefault() throws Exception {
    assertFalse(LogicalTasks.PARK_EDGES, "park edges are opt-in");
    assertFalse(new LockSupportInstrumentation().isEnabled(), "the LockSupport module is off");
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      executor.submit(() -> {
        sleep(60);
        queue.add("v");
      });
      assertEquals("v", queue.take());
    }
    PROFILING.awaitSegmentsQuiet();
    root.finish();

    assertEquals(
        new ArrayList<List<Long>>(), PROFILING.edgesOfKind(COMPLETE), PROFILING.toString());
    assertEquals(
        1, PROFILING.segmentsOf(ROOT).size(), "the root's park is not split: " + PROFILING);
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
