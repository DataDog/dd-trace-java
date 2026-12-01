package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_REUSE_RESUBMITTED_TASKS;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Opt-in reuse of a resubmitted runnable's task: a serial executor drained once per message (as
 * gRPC's SerializingExecutor) records one task. Forked: the flag is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_REUSE_RESUBMITTED_TASKS, value = "true")
class LogicalTaskReuseForkedTest extends AbstractInstrumentationTest {
  private static final int MESSAGES = 5;

  private final CompletableFutureLogicalTaskForkedTest.RecordingSink sink =
      new CompletableFutureLogicalTaskForkedTest.RecordingSink();
  // typed Object: test class signatures must not name bootstrap classes
  private Object engine;
  private ExecutorService delegate;

  @BeforeEach
  void installEngine() {
    assertTrue(LogicalTasks.REUSE_RESUBMITTED);
    LogicalTasks installed = new LogicalTasks(sink, 1.0, 2000, SECONDS.toNanos(60));
    LogicalTasks.install(installed);
    engine = installed;
    delegate = Executors.newSingleThreadExecutor(r -> new Thread(r, "grpc-default-executor-1"));
  }

  @AfterEach
  void uninstallEngine() {
    LogicalTasks.uninstall((LogicalTasks) engine);
    delegate.shutdownNow();
  }

  @Test
  void serialExecutorDrainedPerMessageRecordsOneTask() throws Exception {
    SerialExecutor serial = new SerialExecutor(delegate);
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      for (int i = 0; i < MESSAGES; i++) {
        CountDownLatch ran = new CountDownLatch(1);
        serial.execute(ran::countDown);
        assertTrue(ran.await(10, SECONDS));
        serial.awaitIdle();
      }
    }
    sink.awaitSegmentsQuiet();
    root.finish();

    assertEquals(MESSAGES, serial.drains, "each message drained the queue on its own");
    List<List<Long>> forks = sink.edgesOfKind(FORK);
    assertEquals(1, forks.size(), "one FORK for the first drain only");
    int task = forks.get(0).get(1).intValue();
    assertEquals(setOf(task), sink.segmentTaskIds());
    List<long[]> segments = sink.segmentsOf(task);
    assertEquals(MESSAGES, segments.size(), "one segment per drain, all under the first id");
    Set<Long> readyTicks = new HashSet<>();
    for (long[] segment : segments) {
      readyTicks.add(segment[0]);
    }
    assertEquals(MESSAGES, readyTicks.size(), "each drain keeps its own ready time");
  }

  @Test
  void runnableThatResubmitsItselfKeepsItsTask() throws Exception {
    SerialExecutor serial = new SerialExecutor(delegate);
    AgentSpan root = startSpan("test", "root.op");
    CountDownLatch done = new CountDownLatch(MESSAGES);
    try (ContextScope ignored = activateSpan(root)) {
      // each message queues the next from inside the drain, which then reschedules itself
      serial.execute(new Chain(serial, done));
    }
    assertTrue(done.await(10, SECONDS));
    serial.awaitIdle();
    sink.awaitSegmentsQuiet();
    root.finish();

    assertTrue(serial.drains > 1, "the drain rescheduled itself");
    assertEquals(1, sink.edgesOfKind(FORK).size());
    assertEquals(1, sink.segmentTaskIds().size());
  }

  private static Set<Integer> setOf(Integer... values) {
    Set<Integer> set = new HashSet<>();
    for (Integer value : values) {
      set.add(value);
    }
    return set;
  }

  /** Queues itself again during a drain; the drain then reschedules for it. */
  private static final class Chain implements Runnable {
    private final SerialExecutor serial;
    private final CountDownLatch done;

    Chain(SerialExecutor serial, CountDownLatch done) {
      this.serial = serial;
      this.done = done;
    }

    @Override
    public void run() {
      done.countDown();
      if (done.getCount() > 0) {
        serial.queue.add(this);
      }
    }
  }

  /**
   * gRPC's SerializingExecutor in miniature: drains its queue on the delegate, one drain at once.
   */
  private static final class SerialExecutor implements Executor, Runnable {
    final ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final Executor delegate;
    volatile int drains;

    SerialExecutor(Executor delegate) {
      this.delegate = delegate;
    }

    @Override
    public void execute(Runnable r) {
      queue.add(r);
      schedule();
    }

    private void schedule() {
      if (scheduled.compareAndSet(false, true)) {
        delegate.execute(this);
      }
    }

    @Override
    public void run() {
      drains++;
      List<Runnable> batch = new ArrayList<>();
      Runnable r;
      while ((r = queue.poll()) != null) {
        batch.add(r);
      }
      batch.forEach(Runnable::run);
      scheduled.set(false);
      if (!queue.isEmpty()) {
        schedule(); // from inside this run, under its own task
      }
    }

    void awaitIdle() throws InterruptedException {
      long deadline = System.nanoTime() + SECONDS.toNanos(10);
      while ((scheduled.get() || !queue.isEmpty()) && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
    }
  }
}
