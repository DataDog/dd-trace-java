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
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * One CPA task per task run on a virtual thread: the executor's runner, the virtual thread and its
 * scheduler continuations fork none of their own. Forked: the CPA engine is configured once per
 * JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadExecutorLogicalTaskForkedTest extends AbstractInstrumentationTest {
  private static final CpaRecorder PROFILING = new CpaRecorder();
  private static final int TASKS = 4;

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
  void supplyAsyncOnVirtualThreadPerTaskExecutorForksOneTaskPerSupplier() {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      List<CompletableFuture<Integer>> futures = new ArrayList<>();
      for (int i = 0; i < TASKS; i++) {
        futures.add(CompletableFuture.supplyAsync(new ParkingSupplier(), executor));
      }
      CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0])).join();
    }
    root.finish();

    List<CpaRecorder.Edge> forks = PROFILING.edges(LogicalTaskSink.FORK);
    assertEquals(
        TASKS, forks.size(), "one FORK per supplier: " + forks + " " + PROFILING.segments());
    Set<Integer> tasks = new TreeSet<>();
    for (CpaRecorder.Edge fork : forks) {
      assertEquals(1, fork.from(), "forked by the root: " + forks);
      tasks.add(fork.to());
    }
    assertEquals(TASKS, tasks.size(), "distinct tasks: " + forks);
    assertSegmentsOnlyOf(tasks, ParkingSupplier.class.getName());
    for (CpaRecorder.Edge join : PROFILING.edges(LogicalTaskSink.JOIN_AND)) {
      assertTrue(tasks.contains(join.from()), "join input is a supplier task: " + join);
    }
    assertEquals(1, PROFILING.anchors(), "one root anchor");
  }

  @Test
  void executedRunnableIsOneTaskNamedAfterIt() {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      executor.execute(new ParkingRunnable());
    }
    root.finish();

    List<CpaRecorder.Edge> forks = PROFILING.edges(LogicalTaskSink.FORK);
    assertEquals(
        1, forks.size(), "one FORK for the runnable: " + forks + " " + PROFILING.segments());
    assertSegmentsOnlyOf(Set.of(forks.get(0).to()), ParkingRunnable.class.getName());
  }

  @Test
  void virtualThreadRunningAFutureAdoptsItsTask() throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    ParkingFuture future;
    try (ContextScope ignored = activateSpan(root)) {
      future = new ParkingFuture();
      Thread thread = Thread.ofVirtual().start(future);
      assertTrue(thread.join(Duration.ofSeconds(10)), "virtual thread did not finish");
    }
    root.finish();

    assertEquals(7, future.get(10, TimeUnit.SECONDS));
    List<CpaRecorder.Edge> forks = PROFILING.edges(LogicalTaskSink.FORK);
    assertEquals(1, forks.size(), "one FORK for the future: " + forks + " " + PROFILING.segments());
    // FutureTask loaded before the test agent does not unwrap to its callable
    assertSegmentsOnlyOf(
        Set.of(forks.get(0).to()), ParkingFuture.class.getName(), ParkingCallable.class.getName());
  }

  @Test
  void startedVirtualThreadForksOneTask() throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      Thread thread = Thread.ofVirtual().start(new ParkingRunnable());
      assertTrue(thread.join(Duration.ofSeconds(10)), "virtual thread did not finish");
    }
    root.finish();

    List<CpaRecorder.Edge> forks = PROFILING.edges(LogicalTaskSink.FORK);
    assertEquals(
        1, forks.size(), "one FORK for the virtual thread: " + forks + " " + PROFILING.segments());
    assertSegmentsOnlyOf(Set.of(forks.get(0).to()), ParkingRunnable.class.getName());
  }

  /**
   * Every segment off the root task belongs to {@code tasks}, all typed one of {@code types}, and
   * each task has one.
   */
  private static void assertSegmentsOnlyOf(Set<Integer> tasks, String... types) {
    List<CpaRecorder.Segment> segments = PROFILING.segments();
    Set<Integer> withSegments = new TreeSet<>();
    for (CpaRecorder.Segment segment : segments) {
      if (segment.taskId() == 1) {
        continue; // the root's own segments, on the test thread
      }
      assertTrue(tasks.contains(segment.taskId()), "segment of another task: " + segment);
      assertTrue(Set.of(types).contains(segment.taskType()), "task type: " + segment);
      withSegments.add(segment.taskId());
    }
    assertEquals(tasks, withSegments, "every task ran: " + segments);
    assertFalse(segments.isEmpty());
  }

  private static void park() {
    // yielding unmounts the virtual thread, so the task spans a remount; a timed park would also
    // fork the JDK 21 unpark task, which FutureTask loaded before the test agent cannot name
    Thread.yield();
  }

  static final class ParkingSupplier implements Supplier<Integer> {
    @Override
    public Integer get() {
      park();
      return 1;
    }
  }

  static final class ParkingCallable implements Callable<Integer> {
    @Override
    public Integer call() {
      park();
      return 7;
    }
  }

  /** Captured by its own constructor, before the virtual thread that runs it is created. */
  static final class ParkingFuture extends FutureTask<Integer> {
    ParkingFuture() {
      super(new ParkingCallable());
    }

    @Override
    public void run() {
      super.run();
    }
  }

  static final class ParkingRunnable implements Runnable {
    @Override
    public void run() {
      park();
    }
  }
}
