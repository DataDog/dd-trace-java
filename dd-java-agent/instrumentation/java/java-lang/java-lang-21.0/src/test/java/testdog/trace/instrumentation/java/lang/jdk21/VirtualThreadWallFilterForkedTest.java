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
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A virtual thread with a context keeps its carrier in the wall-clock thread filter on every mount,
 * remounts included, and takes it out at every unmount. Forked: the CPA engine is configured once
 * per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadWallFilterForkedTest extends AbstractInstrumentationTest {
  private static final CpaRecorder PROFILING = new CpaRecorder();
  private static final int PARKS = 3;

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
    PROFILING.reset();
  }

  @Test
  void threadStartedWithAContextAttachesItsCarrierOnEveryMount() throws Exception {
    String name = "cpa-filter-with-context";
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      join(Thread.ofVirtual().name(name).start(VirtualThreadWallFilterForkedTest::parks));
    }
    root.finish();

    assertAttachedOnEveryMount(PROFILING.filterCallsOn(name));
  }

  @Test
  void threadStartedWithoutContextAttachesItsCarrierWhileItsSpanIsActive() throws Exception {
    String name = "cpa-filter-without-context";
    join(
        Thread.ofVirtual()
            .name(name)
            .start(() -> {
              AgentSpan span = startSpan("test", "virtual.root");
              try (ContextScope ignored = activateSpan(span)) {
                parks();
              }
              span.finish();
            }));

    assertAttachedOnEveryMount(PROFILING.filterCallsOn(name));
  }

  /** Attach and detach alternate, from the first mount with a context to the last unmount. */
  private static void assertAttachedOnEveryMount(List<String> calls) {
    assertEquals(2 * (PARKS + 1), calls.size(), "an attach and a detach per mount: " + calls);
    for (int i = 0; i < calls.size(); i++) {
      assertEquals(i % 2 == 0 ? "attach" : "detach", calls.get(i), "alternate: " + calls);
    }
  }

  private static void join(Thread thread) throws InterruptedException {
    assertTrue(thread.join(Duration.ofSeconds(10)), "virtual thread did not finish");
  }

  private static void parks() {
    // each park unmounts the virtual thread from its carrier
    for (int i = 0; i < PARKS; i++) {
      LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
    }
  }
}
