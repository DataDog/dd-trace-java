package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_PARK_EDGES;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import testdog.trace.instrumentation.java.lang.jdk21.VirtualThreadLogicalTaskForkedTest.RecordingIntegration;

/**
 * A virtual thread that remounts after parking on a queue gets an edge from the sampled task that
 * fed the queue, and none when its park ended by timeout. Forked: the CPA engine is configured once
 * per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = PROFILING_CPA_PARK_EDGES, value = "true")
class VirtualThreadUnparkEdgeForkedTest extends AbstractInstrumentationTest {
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
  void virtualThreadParkedOnAQueueGetsTheEdgeFromTheVirtualThreadThatFeedsIt() throws Exception {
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

    assertEquals(
        1,
        count(PROFILING.edges(), 3, 2, LogicalTaskSink.COMPLETE),
        "feeder (3) -> reader (2) once: " + PROFILING.edges());
    assertTrue(PROFILING.segmentsOf(2) >= 2, "one segment per mount: " + PROFILING.segmentsOf(2));
  }

  @Test
  void virtualThreadWokenByTheDispatchOfALinkedResumeGetsNoSecondEdge() throws Exception {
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
                // as a coroutine resume does once it emitted its edge into the resumed task
                Object dispatch = LogicalTasks.beginResumeDispatch();
                assertNotNull(dispatch, "park edges are on and the feeder runs a task");
                try {
                  queue.add("v");
                } finally {
                  LogicalTasks.endResumeDispatch(dispatch);
                }
              });
      assertTrue(reader.join(Duration.ofSeconds(10)), "reader did not finish");
      assertTrue(feeder.join(Duration.ofSeconds(10)), "feeder did not finish");
    }
    root.finish();

    assertEquals(
        0,
        count(PROFILING.edges(), 3, 2, LogicalTaskSink.COMPLETE),
        "no wake edge from the feeder (3) into the reader (2): " + PROFILING.edges());
    assertTrue(PROFILING.segmentsOf(2) >= 2, "one segment per mount: " + PROFILING.segmentsOf(2));
  }

  @Test
  void virtualThreadWhoseTimedPollTimesOutGetsNoEdge() throws Exception {
    LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      Thread reader =
          Thread.ofVirtual()
              .name("cpa-reader")
              .start(() -> {
                try {
                  assertNull(queue.poll(40, TimeUnit.MILLISECONDS));
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              });
      assertTrue(reader.join(Duration.ofSeconds(10)), "reader did not finish");
    }
    root.finish();

    for (List<Long> edge : PROFILING.edges()) {
      assertTrue(
          edge.get(1) != 2 || edge.get(2) == LogicalTaskSink.FORK,
          "no wake edge into the reader: " + PROFILING.edges());
    }
    assertTrue(PROFILING.segmentsOf(2) >= 2, "the park still unmounted the thread");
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
