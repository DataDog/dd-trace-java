package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_PARK_EDGES;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import testdog.trace.instrumentation.java.lang.jdk21.VirtualThreadLogicalTaskForkedTest.RecordingIntegration;

/**
 * A virtual thread that re-attaches the stored context of its trace's root (a callback such as a
 * Reactive Streams {@code onComplete}) and ends a park from there is the one that wakes the parked
 * task: the wake edge comes from the virtual thread's task, not from the root. Forked: the CPA
 * engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = PROFILING_CPA_PARK_EDGES, value = "true")
class VirtualThreadReattachedWakeForkedTest extends AbstractInstrumentationTest {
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

  @BeforeEach
  void reset() {
    PROFILING.reset();
  }

  @Test
  void rootParkedOnAQueueGetsTheEdgeFromTheVirtualThreadThatReattachedItsContext()
      throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    Thread main = Thread.currentThread();
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      // typed Object: test class signatures name no bootstrap class
      Object stored = Context.current();
      Thread worker =
          Thread.ofVirtual()
              .name("cpa-worker")
              .start(() -> {
                awaitWaiting(main);
                sleep(20);
                try (ContextScope reattached = ((Context) stored).attach()) {
                  queue.add("v");
                }
              });
      assertEquals("v", queue.take());
      assertTrue(worker.join(Duration.ofSeconds(10)), "worker did not finish");
    }
    root.finish();

    assertEquals(
        1,
        count(PROFILING.edges(), 2, 1, LogicalTaskSink.COMPLETE),
        "worker (2) -> root (1) once: " + PROFILING.edges());
    assertEquals(
        0,
        count(PROFILING.edges(), 1, 1, LogicalTaskSink.COMPLETE),
        "no edge from the root to itself: " + PROFILING.edges());
  }

  @Test
  void virtualThreadParkedOnAQueueGetsTheEdgeFromTheFeederThatReattachedTheRootContext()
      throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      // typed Object: test class signatures name no bootstrap class
      Object stored = Context.current();
      Thread reader =
          Thread.ofVirtual()
              .name("cpa-reader")
              .start(() -> {
                try {
                  queue.take();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              });
      awaitWaiting(reader);
      Thread feeder =
          Thread.ofVirtual()
              .name("cpa-feeder")
              .start(() -> {
                sleep(20);
                try (ContextScope reattached = ((Context) stored).attach()) {
                  queue.add("v");
                }
              });
      assertTrue(reader.join(Duration.ofSeconds(10)), "reader did not finish");
      assertTrue(feeder.join(Duration.ofSeconds(10)), "feeder did not finish");
    }
    root.finish();

    // tasks: 2 the reader, 3 the feeder
    assertEquals(
        1,
        count(PROFILING.edges(), 3, 2, LogicalTaskSink.COMPLETE),
        "feeder (3) -> reader (2) once: " + PROFILING.edges());
    assertEquals(
        0,
        count(PROFILING.edges(), 1, 2, LogicalTaskSink.COMPLETE),
        "not from the root (1): " + PROFILING.edges());
  }

  private static void awaitWaiting(Thread thread) {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      if (thread.getState() == Thread.State.WAITING) {
        return;
      }
      sleep(1);
    }
    throw new AssertionError("the thread never parked");
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static int count(List<List<Long>> edges, long from, long to, byte kind) {
    int n = 0;
    for (List<Long> e : new ArrayList<>(edges)) {
      if (e.get(0) == from && e.get(1) == to && e.get(2) == kind) {
        n++;
      }
    }
    return n;
  }
}
