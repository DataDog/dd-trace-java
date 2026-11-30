package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.TestProfilingContextIntegration;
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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Forked: the CPA engine is configured once per JVM. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadLogicalTaskForkedTest extends AbstractInstrumentationTest {
  private static final String VIRTUAL_THREAD = "cpa-virtual";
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
  void virtualThreadIsATaskWhoseSegmentsEndAtEachUnmount() throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      Thread thread =
          Thread.ofVirtual()
              .name(VIRTUAL_THREAD)
              .start(() -> {
                // parking unmounts the virtual thread from its carrier
                LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
                LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
              });
      assertTrue(thread.join(Duration.ofSeconds(10)), "virtual thread did not finish");
    }
    root.finish();

    assertEquals(List.of(1L, 2L, (long) LogicalTaskSink.FORK), PROFILING.edges().get(0));
    List<Integer> ids = PROFILING.idsOn(VIRTUAL_THREAD);
    assertTrue(ids.size() >= 6, "set on every mount, cleared on every unmount: " + ids);
    for (int i = 0; i < ids.size(); i++) {
      assertEquals(i % 2 == 0 ? 2 : 0, ids.get(i), "mount/unmount alternate: " + ids);
    }
    assertTrue(
        PROFILING.segmentsOf(2) >= 3, "one segment per mount, got " + PROFILING.segmentsOf(2));
    assertEquals(
        List.of(VirtualThreadLogicalTaskForkedTest.class.getName() + "$$Lambda"),
        PROFILING.typesOfTask2());
    assertEquals(
        List.of((int) LogicalTaskSink.READY_KNOWN),
        PROFILING.flagsOfTask2(),
        "ready when the thread was started");
    assertEquals(1, PROFILING.anchors(), "one root anchor");
  }

  /** Records CPA events per calling thread. */
  static final class RecordingIntegration extends TestProfilingContextIntegration {
    private final AtomicLong ticks = new AtomicLong();
    private final Map<String, List<Integer>> ids = new ConcurrentHashMap<>();
    private final List<List<Long>> edges = new ArrayList<>();
    private final List<Integer> segments = new ArrayList<>();
    private final List<String> types = new ArrayList<>();
    private final List<Integer> flagsOfTask2 = new ArrayList<>();
    private int anchors;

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
            synchronized (RecordingIntegration.this) {
              if ((flags & LogicalTaskSink.ANCHOR) != 0) {
                anchors++;
                return;
              }
              segments.add(taskId);
              if (taskId == 2 && !types.contains(taskType)) {
                types.add(taskType);
              }
              if (taskId == 2 && !flagsOfTask2.contains((int) flags)) {
                flagsOfTask2.add((int) flags);
              }
            }
          }

          @Override
          public void recordLogicalEdge(
              long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
            synchronized (RecordingIntegration.this) {
              edges.add(List.of((long) fromTaskId, (long) toTaskId, (long) kind));
            }
          }
        };

    @Override
    public LogicalTaskSink logicalTaskSink() {
      return sink;
    }

    synchronized void reset() {
      ids.clear();
      edges.clear();
      segments.clear();
      types.clear();
      flagsOfTask2.clear();
      anchors = 0;
    }

    synchronized List<List<Long>> edges() {
      return new ArrayList<>(edges);
    }

    List<Integer> idsOn(String thread) {
      List<Integer> recorded = ids.get(thread);
      return recorded != null ? new ArrayList<>(recorded) : List.of();
    }

    synchronized int segmentsOf(int taskId) {
      int count = 0;
      for (int id : segments) {
        if (id == taskId) {
          count++;
        }
      }
      return count;
    }

    synchronized List<String> typesOfTask2() {
      return new ArrayList<>(types);
    }

    synchronized List<Integer> flagsOfTask2() {
      return new ArrayList<>(flagsOfTask2);
    }

    synchronized int anchors() {
      return anchors;
    }
  }
}
