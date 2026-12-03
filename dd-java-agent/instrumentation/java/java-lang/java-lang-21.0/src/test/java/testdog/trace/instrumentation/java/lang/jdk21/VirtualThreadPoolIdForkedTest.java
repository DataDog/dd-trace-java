package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Virtual-thread tasks claim the carrier pool, so Pool Pivot can name it. Forked, with one test:
 * the pool is named JVM-wide at the first mount.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadPoolIdForkedTest extends AbstractInstrumentationTest {
  private static final CpaRecorder PROFILING = new CpaRecorder();
  private static final String CARRIER_POOL = "ForkJoinPool-\\d+-worker-";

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
  void virtualThreadTasksClaimTheCarrierPool() throws Exception {
    Thread unstarted = Thread.ofVirtual().name("named-like-a-pool-7").unstarted(() -> {});
    assertEquals("VirtualThreadScheduler", LogicalTasks.poolIdOf(unstarted), "before any mount");

    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      Thread thread =
          // yields, so it remounts: a timed park would also fork the JDK 21 unpark task, which
          // FutureTask loaded before the test agent cannot name, on the unparker thread
          Thread.ofVirtual().start(Thread::yield);
      assertTrue(thread.join(Duration.ofSeconds(10)), "virtual thread did not finish");
    }
    root.finish();

    assertTrue(
        LogicalTasks.poolIdOf(unstarted).matches(CARRIER_POOL),
        "every virtual thread reports the carrier pool: " + LogicalTasks.poolIdOf(unstarted));
    List<CpaRecorder.Segment> segments = PROFILING.segments();
    boolean sawVirtualTask = false;
    for (CpaRecorder.Segment segment : segments) {
      if (segment.taskId() != 1) {
        sawVirtualTask = true;
        assertTrue(segment.poolId().matches(CARRIER_POOL), "carrier pool: " + segment);
      }
    }
    assertTrue(sawVirtualTask, "no segment of the virtual thread's task: " + segments);
  }
}
