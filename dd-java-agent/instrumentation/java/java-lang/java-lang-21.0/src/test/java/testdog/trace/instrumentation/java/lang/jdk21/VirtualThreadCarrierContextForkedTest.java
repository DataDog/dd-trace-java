package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * The carrier's profiler context follows the mounted virtual thread: bound while it runs traced
 * work, cleared at every unmount. Forked: the CPA engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadCarrierContextForkedTest extends AbstractInstrumentationTest {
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
  void everyUnmountClearsTheCarrierOfAThreadStartedWithAContext() throws Exception {
    String name = "cpa-started-with-context";
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      join(Thread.ofVirtual().name(name).start(VirtualThreadCarrierContextForkedTest::parks));
    }
    root.finish();

    List<Boolean> bindings = PROFILING.bindingsOn(name);
    assertFalse(bindings.isEmpty(), "no profiler context binding from the virtual thread");
    assertFalse(bindings.get(bindings.size() - 1), "the last unmount clears: " + bindings);
    long clears = bindings.stream().filter(bound -> !bound).count();
    assertTrue(clears >= PARKS + 1, "a clear per unmount: " + bindings);
  }

  @Test
  void threadStartedWithoutContextBindsTheCarrierToItsOwnSpan() throws Exception {
    String name = "cpa-started-without-context";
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

    List<Boolean> bindings = PROFILING.bindingsOn(name);
    assertTrue(bindings.contains(true), "a remount binds the thread's span: " + bindings);
    int lastBind = bindings.lastIndexOf(true);
    assertTrue(
        lastBind < bindings.size() - 1 && !bindings.get(lastBind + 1),
        "the unmount after a bind clears: " + bindings);
    assertFalse(bindings.get(bindings.size() - 1), "the last unmount clears: " + bindings);
    assertEquals(PARKS, bindings.stream().filter(bound -> bound).count(), "one bind per remount");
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
