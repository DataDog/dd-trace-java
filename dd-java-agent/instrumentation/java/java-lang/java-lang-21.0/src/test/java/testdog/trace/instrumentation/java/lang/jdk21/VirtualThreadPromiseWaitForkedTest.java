package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.java.concurrent.SkipCompletableFutureContextCapture;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A task blocked on a promise gets its COMPLETE edge from the task that completes it, when either
 * side is a virtual thread and the woken waiter runs the Waiter ahead of the completer. Forked: the
 * CPA engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadPromiseWaitForkedTest extends AbstractInstrumentationTest {
  private static final int ROOT = 1;
  private static final int MAX_HOLD_ATTEMPTS = 50;
  private static final CpaRecorder PROFILING = new CpaRecorder();

  private ExecutorService pool;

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
    pool = Executors.newFixedThreadPool(2, r -> new Thread(r, "promise-pool"));
  }

  @AfterEach
  void shutDown() {
    pool.shutdownNow();
  }

  @Test
  void rootJoinRunByTheWokenRootGetsTheEdgeFromTheVirtualThreadThatCompletes() throws Exception {
    runUntilHeld(promise -> {
      promise.waiter = Thread.currentThread();
      AgentSpan root = startSpan("test", "root.op");
      try (ContextScope ignored = activateSpan(root)) {
        Thread waiter = Thread.currentThread();
        Thread completer = Thread.ofVirtual().start(() -> completeWhenParked(promise, waiter));
        promise.join();
        promise.release.countDown();
        assertTrue(completer.join(Duration.ofSeconds(10)), "the virtual thread finished");
      }
      root.finish();
    });

    // task 2 is the virtual thread
    assertOneEdge(ROOT, 2);
  }

  @Test
  void virtualThreadJoinRunByTheWokenVirtualThreadGetsTheEdgeFromTheCompleter() throws Exception {
    runUntilHeld(promise -> {
      AgentSpan root = startSpan("test", "root.op");
      try (ContextScope ignored = activateSpan(root)) {
        Thread waiter =
            Thread.ofVirtual()
                .start(() -> {
                  promise.join();
                  promise.release.countDown();
                });
        promise.waiter = waiter;
        pool.submit(() -> completeWhenParked(promise, waiter));
        assertTrue(waiter.join(Duration.ofSeconds(10)), "the virtual thread finished");
      }
      root.finish();
    });

    // task 2 is the waiting virtual thread, task 3 the pool thread that completes
    assertOneEdge(2, 3);
  }

  /**
   * Runs {@code scenario} on a fresh promise and trace until its completer was held in the hold
   * dependent, i.e. the woken waiter ran the Waiter ahead of it. The JDK wake-up races the
   * completer to that dependent, so an attempt where the waiter got there first is repeated; the
   * test fails, never passes vacuously, if no attempt is held.
   */
  private void runUntilHeld(HeldScenario scenario) throws Exception {
    for (int attempt = 0; attempt < MAX_HOLD_ATTEMPTS; attempt++) {
      PROFILING.reset();
      HeldPromise promise = new HeldPromise();
      scenario.run(promise);
      if (promise.held.get() != null) {
        return;
      }
    }
    fail("the woken waiter never ran the Waiter ahead of the completer in " + MAX_HOLD_ATTEMPTS);
  }

  interface HeldScenario {
    void run(HeldPromise promise) throws Exception;
  }

  private static void assertOneEdge(int to, int from) {
    List<CpaRecorder.TimedEdge> edges = PROFILING.edgesInto(to, COMPLETE);
    assertEquals(1, edges.size(), "one COMPLETE edge into the waiter: " + edges);
    assertEquals(from, edges.get(0).from(), "from the task that completes: " + edges);
  }

  /** Completes {@code promise} once {@code waiter} is parked on it, so completing ends the wait. */
  private static void completeWhenParked(HeldPromise promise, Thread waiter) {
    long deadline = System.nanoTime() + SECONDS.toNanos(30);
    BooleanSupplier parked =
        () -> {
          Thread.State state = waiter.getState();
          return promise.getNumberOfDependents() > 0
              && (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING);
        };
    while (!parked.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.yield();
    }
    promise.complete("v");
  }

  /**
   * A promise whose completer stops in a dependent that sits between the wait's wake-up and the
   * Waiter: the woken waiter pops the Waiter itself while the completer is held.
   */
  static final class HeldPromise extends CompletableFuture<String> {
    volatile Thread waiter;
    final CountDownLatch release = new CountDownLatch(1);
    final AtomicReference<Thread> held = new AtomicReference<>();
    private final AtomicBoolean installed = new AtomicBoolean();

    @Override
    public CompletableFuture<String> whenComplete(BiConsumer<? super String, ? super Throwable> a) {
      CompletableFuture<String> stage = super.whenComplete(a);
      if (a.getClass().getName().endsWith("$Waiter") && installed.compareAndSet(false, true)) {
        super.whenComplete(new Hold());
      }
      return stage;
    }

    private final class Hold
        implements BiConsumer<String, Throwable>, SkipCompletableFutureContextCapture {
      @Override
      public void accept(String value, Throwable error) {
        if (Thread.currentThread() != waiter) {
          held.set(Thread.currentThread());
          try {
            release.await(30, SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
      }
    }
  }
}
