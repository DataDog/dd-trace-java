package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import datadog.context.ContextScope;
import datadog.environment.JavaVirtualMachine;
import datadog.environment.ThreadSupport;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The CPA wait hook sits in the private JDK methods that {@code CompletableFuture.join/get} and
 * {@code FutureTask.get} call only on a pending future. The counting futures make the hook visible:
 * its entry calls {@code isDone()}, which those public methods never call themselves.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "0")
class LogicalTaskPendingWaitHookForkedTest extends AbstractInstrumentationTest {
  private static final List<String> ONE_WAIT = Arrays.asList("suspend", "resume");
  private static final LogicalTaskActiveRootWaitForkedTest.WaitRecorder PROFILING =
      new LogicalTaskActiveRootWaitForkedTest.WaitRecorder();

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
  void joinAndGetOfDoneFuturesRunNoWaitAdvice() throws Exception {
    CountingFuture<String> future = new CountingFuture<>();
    future.complete("v");
    CountingTask task = new CountingTask();
    task.run();
    future.isDoneCalls.set(0);
    task.isDoneCalls.set(0);
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      assertEquals("v", future.join());
      assertEquals("v", future.get());
      assertEquals("v", future.get(1, SECONDS));
      assertEquals("v", task.get());
      assertEquals("v", task.get(1, SECONDS));
    }
    root.finish();

    assertEquals(0, future.isDoneCalls.get(), "a wait advice ran for a done CompletableFuture");
    assertEquals(0, task.isDoneCalls.get(), "a wait advice ran for a done FutureTask");
    assertTrue(PROFILING.waitsOn(Thread.currentThread()).isEmpty());
  }

  @Test
  void pendingJoinRunsTheWaitAdvice() throws Exception {
    Thread waiter = Thread.currentThread();
    CountingFuture<String> future = new CountingFuture<>();
    Thread completer = completeOnceUncounted(waiter, future);
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      assertEquals("v", future.join(), "completed once the waiter was uncounted");
    }
    root.finish();
    completer.join();

    assertTrue(future.isDoneCalls.get() > 0, "the wait advice ran");
    assertEquals(ONE_WAIT, PROFILING.waitsOn(waiter));
  }

  @Test
  void pendingFutureTaskGetRunsTheWaitAdvice() throws Exception {
    Thread waiter = Thread.currentThread();
    CountingTask task = new CountingTask(() -> PROFILING.awaitDepth(waiter, 1) ? "v" : "late");

    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      executor.execute(task);
      assertEquals("v", task.get(10, SECONDS), "ran once the waiter was uncounted");
    }
    root.finish();

    assertTrue(task.isDoneCalls.get() > 0, "the wait advice ran");
    assertEquals(ONE_WAIT, PROFILING.waitsOn(waiter));
  }

  @Test
  void zeroTimeoutGetsOnPendingFuturesRecount() {
    Thread waiter = Thread.currentThread();
    CompletableFuture<String> never = new CompletableFuture<>();
    FutureTask<String> notRun = new FutureTask<>(() -> "v");
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      assertThrows(TimeoutException.class, () -> never.get(0, MILLISECONDS));
      // awaitDone returns at once here; get throws only after the wait exit ran
      assertThrows(TimeoutException.class, () -> notRun.get(0, MILLISECONDS));
    }
    root.finish();

    assertEquals(
        Arrays.asList("suspend", "resume", "suspend", "resume"), PROFILING.waitsOn(waiter));
  }

  @Test
  void getsOfAnInterruptedThreadRecount() {
    Thread waiter = Thread.currentThread();
    CompletableFuture<String> never = new CompletableFuture<>();
    FutureTask<String> notRun = new FutureTask<>(() -> "v");
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      waiter.interrupt();
      assertThrows(InterruptedException.class, never::get);
      waiter.interrupt();
      assertThrows(InterruptedException.class, notRun::get);
    } finally {
      Thread.interrupted();
    }
    root.finish();

    assertEquals(
        Arrays.asList("suspend", "resume", "suspend", "resume"), PROFILING.waitsOn(waiter));
  }

  @Test
  void timedGetsThatParkThenTimeOutRecount() {
    Thread waiter = Thread.currentThread();
    CountingFuture<String> never = new CountingFuture<>();
    CountingTask notRun = new CountingTask();
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      assertThrows(TimeoutException.class, () -> never.get(30, MILLISECONDS));
      assertThrows(TimeoutException.class, () -> notRun.get(30, MILLISECONDS));
    }
    root.finish();

    assertTrue(never.isDoneCalls.get() > 0, "the CompletableFuture wait advice ran");
    assertTrue(notRun.isDoneCalls.get() > 0, "the FutureTask wait advice ran");
    assertEquals(
        Arrays.asList("suspend", "resume", "suspend", "resume"), PROFILING.waitsOn(waiter));
  }

  @Test
  void waitsEndedByAnExceptionalOutcomeRecount() throws Exception {
    Thread waiter = Thread.currentThread();
    CountingFuture<String> joined = new CountingFuture<>();
    CountingFuture<String> got = new CountingFuture<>();
    CountingTask failing =
        new CountingTask(() -> {
          PROFILING.awaitDepth(waiter, 1);
          throw new IllegalStateException("task");
        });
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      Thread completer = failOnceUncounted(waiter, joined);
      assertThrows(CompletionException.class, joined::join);
      completer.join();
      completer = failOnceUncounted(waiter, got);
      assertThrows(ExecutionException.class, got::get);
      completer.join();
      executor.execute(failing);
      assertThrows(ExecutionException.class, () -> failing.get(10, SECONDS));
    }
    root.finish();

    assertTrue(joined.isDoneCalls.get() > 0, "the join wait advice ran");
    assertTrue(got.isDoneCalls.get() > 0, "the get wait advice ran");
    assertTrue(failing.isDoneCalls.get() > 0, "the FutureTask wait advice ran");
    assertEquals(
        Arrays.asList("suspend", "resume", "suspend", "resume", "suspend", "resume"),
        PROFILING.waitsOn(waiter));
  }

  @Test
  void untracedJoinRunsTheAdviceButMakesNoCall() {
    CountingFuture<String> future = new CountingFuture<>();
    executor.execute(() -> future.complete(sleep50()));
    assertEquals("v", future.join());

    assertTrue(future.isDoneCalls.get() > 0, "the wait advice ran");
    assertTrue(PROFILING.waitsOn(Thread.currentThread()).isEmpty());
  }

  @Test
  void aWaitThatRunsAnotherTaskWaitingNestsOnTheWorker() throws Exception {
    assumeTrue(
        JavaVirtualMachine.isJavaVersionAtLeast(25),
        "from JDK 25 a worker's wait runs the waited-on task of its own pool");
    ForkJoinPool pool = new ForkJoinPool(1);
    CompletableFuture<String> inner = new CompletableFuture<>();
    AtomicReference<Thread> worker = new AtomicReference<>();
    AtomicBoolean nested = new AtomicBoolean();
    Thread completer =
        new Thread(
            () -> {
              Thread w;
              while ((w = worker.get()) == null) {
                Thread.yield();
              }
              nested.set(PROFILING.awaitDepth(w, 2));
              inner.complete("v");
            },
            "cpa-completer");
    completer.start();
    CompletableFuture<String> outer;
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      outer =
          CompletableFuture.supplyAsync(
              () -> {
                worker.set(Thread.currentThread());
                // pushed on this worker's own queue, so the join below runs it inside its wait
                return CompletableFuture.supplyAsync(inner::join, pool).join();
              },
              pool);
    }
    try {
      assertEquals("v", outer.get(10, SECONDS));
    } finally {
      root.finish();
      completer.join();
      pool.shutdownNow();
    }

    assertTrue(nested.get(), "the inner join waited inside the outer one");
    assertEquals(
        Arrays.asList("suspend", "suspend", "resume", "resume"), PROFILING.waitsOn(worker.get()));
  }

  @Test
  void untracedFutureTaskGetRunsTheAdviceButMakesNoCall() throws Exception {
    CountingTask task = new CountingTask(LogicalTaskPendingWaitHookForkedTest::sleep50);
    executor.execute(task);
    assertEquals("v", task.get(10, SECONDS));

    assertTrue(task.isDoneCalls.get() > 0, "the wait advice ran");
    assertTrue(PROFILING.waitsOn(Thread.currentThread()).isEmpty());
  }

  @Test
  void virtualThreadWaitsRunTheAdviceButMakeNoCall() throws Exception {
    Optional<ExecutorService> virtualThreads = ThreadSupport.newVirtualThreadPerTaskExecutor();
    assumeTrue(virtualThreads.isPresent(), "virtual threads need JDK 21+");
    ExecutorService vts = virtualThreads.get();
    CountingFuture<String> future = new CountingFuture<>();
    CountingTask task = new CountingTask(LogicalTaskPendingWaitHookForkedTest::sleep50);
    try {
      Thread virtual =
          vts.submit(
                  () -> {
                    AgentSpan root = startSpan("test", "root.op");
                    try (ContextScope ignored = activateSpan(root)) {
                      executor.execute(() -> future.complete(sleep50()));
                      future.join();
                      executor.execute(task);
                      task.get(10, SECONDS);
                    } finally {
                      root.finish();
                    }
                    return Thread.currentThread();
                  })
              .get(10, SECONDS);

      assertTrue(ThreadSupport.isVirtual(virtual));
      assertTrue(future.isDoneCalls.get() > 0, "the CompletableFuture wait advice ran");
      assertTrue(task.isDoneCalls.get() > 0, "the FutureTask wait advice ran");
      assertTrue(PROFILING.waitsOn(virtual).isEmpty(), "waits: " + PROFILING.waitsOn(virtual));
    } finally {
      vts.shutdownNow();
    }
  }

  private static Thread completeOnceUncounted(Thread waiter, CompletableFuture<String> future) {
    Thread completer =
        new Thread(
            () -> {
              if (PROFILING.awaitDepth(waiter, 1)) {
                future.complete("v");
              } else {
                future.complete("late");
              }
            },
            "cpa-completer");
    completer.start();
    return completer;
  }

  private static Thread failOnceUncounted(Thread waiter, CompletableFuture<String> future) {
    Thread completer =
        new Thread(
            () -> {
              PROFILING.awaitDepth(waiter, 1);
              future.completeExceptionally(new IllegalStateException("future"));
            },
            "cpa-completer");
    completer.start();
    return completer;
  }

  private static String sleep50() {
    try {
      MILLISECONDS.sleep(50);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return "v";
  }

  /** Counts {@code isDone()} calls, the first check of the wait advice. */
  static final class CountingFuture<T> extends CompletableFuture<T> {
    final AtomicInteger isDoneCalls = new AtomicInteger();

    @Override
    public boolean isDone() {
      isDoneCalls.incrementAndGet();
      return super.isDone();
    }
  }

  /** Counts {@code isDone()} calls, the first check of the wait advice. */
  static final class CountingTask extends FutureTask<String> {
    final AtomicInteger isDoneCalls = new AtomicInteger();

    CountingTask() {
      this(() -> "v");
    }

    CountingTask(Callable<String> callable) {
      super(callable);
    }

    @Override
    public boolean isDone() {
      isDoneCalls.incrementAndGet();
      return super.isDone();
    }
  }
}
