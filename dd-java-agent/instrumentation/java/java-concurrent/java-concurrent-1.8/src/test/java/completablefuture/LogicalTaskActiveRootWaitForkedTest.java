package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import datadog.context.ContextScope;
import datadog.environment.ThreadSupport;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.TestProfilingContextIntegration;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A traced platform thread blocked in {@code CompletableFuture.join/get} or {@code FutureTask.get}
 * on a pending future is uncounted from its root's activeCount for exactly the wait, on every exit.
 * No trace is CPA-sampled here (rate 0): the uncount applies to any traced thread. Forked: the CPA
 * engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "0")
class LogicalTaskActiveRootWaitForkedTest extends AbstractInstrumentationTest {
  private static final List<String> ONE_WAIT = Arrays.asList("suspend", "resume");
  private static final WaitRecorder PROFILING = new WaitRecorder();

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
    PROFILING.reset();
    executor = Executors.newFixedThreadPool(2);
  }

  @AfterEach
  void stopPool() {
    executor.shutdownNow();
  }

  @Test
  void pendingJoinUncountsTheWaiterWhileItIsBlocked() {
    Thread waiter = Thread.currentThread();
    AtomicBoolean uncounted = new AtomicBoolean();
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      CompletableFuture.supplyAsync(observeDepth(waiter, uncounted), executor).join();
    }
    root.finish();

    assertTrue(uncounted.get(), "the waiter was uncounted while blocked");
    assertEquals(ONE_WAIT, PROFILING.waitsOn(waiter));
  }

  @Test
  void pendingJoinRecountsAfterAnExceptionalCompletion() {
    Thread waiter = Thread.currentThread();
    AtomicBoolean uncounted = new AtomicBoolean();
    Supplier<String> failing =
        () -> {
          observeDepth(waiter, uncounted).get();
          throw new IllegalStateException("boom");
        };
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      CompletableFuture<String> future = CompletableFuture.supplyAsync(failing, executor);
      assertThrows(CompletionException.class, future::join);
    }
    root.finish();

    assertTrue(uncounted.get());
    assertEquals(ONE_WAIT, PROFILING.waitsOn(waiter));
  }

  @Test
  void timedGetRecountsOnTimeout() {
    Thread waiter = Thread.currentThread();
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      CompletableFuture<String> never = new CompletableFuture<>();
      assertThrows(TimeoutException.class, () -> never.get(20, MILLISECONDS));
    }
    root.finish();

    assertEquals(ONE_WAIT, PROFILING.waitsOn(waiter));
  }

  @Test
  void interruptedGetRecounts() throws Exception {
    Thread waiter = Thread.currentThread();
    Thread interrupter = interruptOnceUncounted(waiter);
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      CompletableFuture<String> never = new CompletableFuture<>();
      assertThrows(InterruptedException.class, never::get);
      Thread.interrupted(); // keep a late interrupt from reaching the next test
    }
    root.finish();
    interrupter.join();

    assertEquals(ONE_WAIT, PROFILING.waitsOn(waiter));
  }

  @Test
  void futureTaskGetUncountsTheWaiterWhileItIsBlocked() throws Exception {
    Thread waiter = Thread.currentThread();
    AtomicBoolean uncounted = new AtomicBoolean();
    Supplier<String> observe = observeDepth(waiter, uncounted);
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      executor.submit((Callable<String>) observe::get).get();
    }
    root.finish();

    assertTrue(uncounted.get(), "the waiter was uncounted while blocked");
    assertEquals(ONE_WAIT, PROFILING.waitsOn(waiter));
  }

  @Test
  void futureTaskGetRecountsAfterTheTaskThrows() {
    Thread waiter = Thread.currentThread();
    AtomicBoolean uncounted = new AtomicBoolean();
    Supplier<String> observe = observeDepth(waiter, uncounted);
    Callable<String> failing =
        () -> {
          observe.get();
          throw new IllegalStateException("boom");
        };
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      Future<String> task = executor.submit(failing);
      assertThrows(ExecutionException.class, task::get);
    }
    root.finish();

    assertTrue(uncounted.get());
    assertEquals(ONE_WAIT, PROFILING.waitsOn(waiter));
  }

  @Test
  void futureTaskTimedGetRecountsOnTimeout() {
    Thread waiter = Thread.currentThread();
    AgentSpan root = startSpan("test", "root.op");
    Future<String> blocked;
    try (ContextScope ignored = activateSpan(root)) {
      blocked = executor.submit(() -> sleepUntilInterrupted());
      assertThrows(TimeoutException.class, () -> blocked.get(20, MILLISECONDS));
    }
    root.finish();
    blocked.cancel(true);

    assertEquals(ONE_WAIT, PROFILING.waitsOn(waiter));
  }

  @Test
  void interruptedFutureTaskGetRecounts() throws Exception {
    Thread waiter = Thread.currentThread();
    Thread interrupter = interruptOnceUncounted(waiter);
    AgentSpan root = startSpan("test", "root.op");
    Future<String> blocked;
    try (ContextScope ignored = activateSpan(root)) {
      blocked = executor.submit(() -> sleepUntilInterrupted());
      assertThrows(InterruptedException.class, blocked::get);
      Thread.interrupted(); // keep a late interrupt from reaching the next test
    }
    root.finish();
    blocked.cancel(true);
    interrupter.join();

    assertEquals(ONE_WAIT, PROFILING.waitsOn(waiter));
  }

  @Test
  void doneFuturesMakeNoCall() throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      CompletableFuture<String> done = CompletableFuture.completedFuture("v");
      done.join();
      done.get();
      done.get(1, SECONDS);
      Future<?> task = executor.submit(() -> {});
      task.get(10, SECONDS); // may wait once: the task can still be running here
      PROFILING.reset();
      task.get();
      task.get(1, SECONDS);
    }
    root.finish();

    assertTrue(PROFILING.waitsOn(Thread.currentThread()).isEmpty());
  }

  @Test
  void untracedWaitMakesNoCall() {
    CompletableFuture.supplyAsync(sleep(), executor).join();

    assertTrue(PROFILING.waitsOn(Thread.currentThread()).isEmpty());
  }

  @Test
  void virtualThreadWaitMakesNoCall() throws Exception {
    Optional<ExecutorService> virtualThreads = ThreadSupport.newVirtualThreadPerTaskExecutor();
    assumeTrue(virtualThreads.isPresent(), "virtual threads need JDK 21+");
    ExecutorService vts = virtualThreads.get();
    try {
      Thread virtual =
          vts.submit(
                  () -> {
                    AgentSpan root = startSpan("test", "root.op");
                    try (ContextScope ignored = activateSpan(root)) {
                      CompletableFuture.supplyAsync(sleep(), executor).join();
                    } finally {
                      root.finish();
                    }
                    return Thread.currentThread();
                  })
              .get(10, SECONDS);
      assertTrue(ThreadSupport.isVirtual(virtual));
      assertTrue(PROFILING.waitsOn(virtual).isEmpty(), "waits: " + PROFILING.waitsOn(virtual));
    } finally {
      vts.shutdownNow();
    }
  }

  /** Returns a supplier that waits until {@code waiter} is inside one uncounted wait. */
  private static Supplier<String> observeDepth(Thread waiter, AtomicBoolean uncounted) {
    return () -> {
      uncounted.set(PROFILING.awaitDepth(waiter, 1));
      return "v";
    };
  }

  private static Thread interruptOnceUncounted(Thread waiter) {
    Thread interrupter =
        new Thread(
            () -> {
              if (PROFILING.awaitDepth(waiter, 1)) {
                waiter.interrupt();
              }
            },
            "cpa-interrupter");
    interrupter.start();
    return interrupter;
  }

  private static String sleepUntilInterrupted() {
    try {
      SECONDS.sleep(30);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return "v";
  }

  private static Supplier<String> sleep() {
    return () -> {
      try {
        MILLISECONDS.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return "v";
    };
  }

  /** Records the wait hook calls per thread, and each thread's current wait depth. */
  static final class WaitRecorder extends TestProfilingContextIntegration {
    private final Map<Thread, List<String>> waits = new ConcurrentHashMap<>();
    private final Map<Thread, Integer> depths = new ConcurrentHashMap<>();

    private final LogicalTaskSink sink =
        new LogicalTaskSink() {
          @Override
          public long currentTicks() {
            return System.nanoTime();
          }

          @Override
          public void setCurrentTaskId(int taskId) {}

          @Override
          public void suspendActiveRoot() {
            record("suspend", 1);
          }

          @Override
          public void resumeActiveRoot() {
            record("resume", -1);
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
              byte flags) {}

          @Override
          public void recordLogicalEdge(
              long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {}
        };

    @Override
    public LogicalTaskSink logicalTaskSink() {
      return sink;
    }

    private synchronized void record(String call, int delta) {
      Thread thread = Thread.currentThread();
      waits.computeIfAbsent(thread, k -> new ArrayList<>()).add(call);
      depths.merge(thread, delta, Integer::sum);
      notifyAll();
    }

    synchronized void reset() {
      waits.clear();
      depths.clear();
    }

    synchronized List<String> waitsOn(Thread thread) {
      List<String> recorded = waits.get(thread);
      return recorded != null ? new ArrayList<>(recorded) : new ArrayList<>();
    }

    /** Waits up to 10 s until {@code thread} is at wait depth {@code depth}. */
    synchronized boolean awaitDepth(Thread thread, int depth) {
      long deadline = System.nanoTime() + SECONDS.toNanos(10);
      while (depths.getOrDefault(thread, 0) != depth) {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
          return false;
        }
        try {
          wait(Math.max(1, NANOSECONDS.toMillis(left)));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return false;
        }
      }
      return true;
    }
  }
}
