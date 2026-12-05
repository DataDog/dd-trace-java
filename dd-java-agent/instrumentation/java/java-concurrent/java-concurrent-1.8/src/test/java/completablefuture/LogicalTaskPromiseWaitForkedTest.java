package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.JOIN_AND;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import completablefuture.LogicalTaskWaitAndSinkForkedTest.RecordingIntegration;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.SkipCompletableFutureContextCapture;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A task blocked on a promise (a future application code completes, e.g. from a gRPC callback) gets
 * its edge from the task that completes it. Forked: {@link LogicalTasks#CONFIGURED} is read once
 * per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class LogicalTaskPromiseWaitForkedTest extends AbstractInstrumentationTest {
  private static final int ROOT = 1;
  private static final int MAX_HOLD_ATTEMPTS = 50;
  // the tracer installs the engine with its scope manager's wait hooks
  private static final RecordingIntegration PROFILING = new RecordingIntegration();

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
    assertTrue(LogicalTasks.CONFIGURED);
    PROFILING.reset();
    AtomicInteger threads = new AtomicInteger();
    executor =
        Executors.newFixedThreadPool(
            2, r -> new Thread(r, "cpa-pool-" + threads.incrementAndGet()));
  }

  @AfterEach
  void stopPool() {
    executor.shutdownNow();
  }

  @Test
  void joinOnAPromiseGetsTheEdgeFromTheTaskThatCompletesIt() throws Exception {
    underRoot(() -> {
      Thread root = Thread.currentThread();
      CompletableFuture<String> promise = new CompletableFuture<>();
      executor.submit(completeWhen(promise, () -> parkedOn(root, promise)));
      promise.join();
    });

    assertEquals(listOf(edge(ROOT, 2, FORK)), PROFILING.edgesOfKind(FORK));
    assertEquals(listOf(edge(2, ROOT, COMPLETE)), PROFILING.edgesOfKind(COMPLETE));
  }

  @Test
  void timedGetOnAPromiseGetsTheEdgeFromTheTaskThatCompletesIt() throws Exception {
    underRoot(() -> {
      Thread root = Thread.currentThread();
      CompletableFuture<String> promise = new CompletableFuture<>();
      executor.submit(completeWhen(promise, () -> parkedOn(root, promise)));
      promise.get(10, SECONDS);
    });

    assertEquals(listOf(edge(2, ROOT, COMPLETE)), PROFILING.edgesOfKind(COMPLETE));
  }

  @Test
  void joinOnAllOfPromisesNamesEachCompleterOnce() throws Exception {
    underRoot(() -> {
      Thread root = Thread.currentThread();
      CompletableFuture<String> first = new CompletableFuture<>();
      CompletableFuture<String> second = new CompletableFuture<>();
      CompletableFuture<Void> both = CompletableFuture.allOf(first, second);
      executor.submit(completeWhen(first, () -> parkedOn(root, both)));
      executor.submit(completeWhen(second, first::isDone));
      both.join();
    });

    assertEquals(
        new HashSet<>(listOf(edge(2, ROOT, JOIN_AND), edge(3, ROOT, JOIN_AND))),
        new HashSet<>(PROFILING.edgesOfKind(JOIN_AND)),
        "no JOIN_AND from 0 at wake for inputs whose completers are known");
    assertEquals(2, PROFILING.edgesOfKind(JOIN_AND).size(), "each input once");
  }

  @Test
  void promiseCompletedOutsideTheTraceIsAnExternalInput() throws Exception {
    underRoot(() -> {
      Thread root = Thread.currentThread();
      CompletableFuture<String> promise = new CompletableFuture<>();
      Thread untraced =
          new Thread(completeWhen(promise, () -> parkedOn(root, promise)), "untraced");
      // started under the root's scope but not instrumented: Thread.start captures nothing here
      untraced.start();
      promise.join();
      untraced.join();
    });

    List<List<Long>> complete = PROFILING.edgesOfKind(COMPLETE);
    assertEquals(1, complete.size(), "edges: " + PROFILING.edges());
    assertEquals(ROOT, complete.get(0).get(1).intValue());
  }

  @Test
  void joinOnAFutureWithAKnownProducerStillGetsOneEdgeAtWake() throws Exception {
    underRoot(() -> {
      Thread root = Thread.currentThread();
      AtomicReference<CompletableFuture<String>> future = new AtomicReference<>();
      CompletableFuture<String> pending =
          CompletableFuture.supplyAsync(
              () -> {
                spinUntil(() -> future.get() != null && parkedOn(root, future.get()));
                return "v";
              },
              executor);
      future.set(pending);
      pending.join();
    });

    assertEquals(listOf(edge(2, ROOT, COMPLETE)), PROFILING.edgesOfKind(COMPLETE));
  }

  @Test
  void promiseCompletedAfterATimedOutGetEmitsNoEdgeIntoTheWaiter() throws Exception {
    underRoot(() -> {
      Thread root = Thread.currentThread();
      AtomicBoolean timedOut = new AtomicBoolean();
      CompletableFuture<String> abandoned = new CompletableFuture<>();
      CompletableFuture<String> awaited = new CompletableFuture<>();
      executor.submit(completeWhen(abandoned, () -> timedOut.get() && parkedOn(root, awaited)));
      executor.submit(completeWhen(awaited, abandoned::isDone));
      assertThrows(TimeoutException.class, () -> abandoned.get(20, MILLISECONDS));
      timedOut.set(true);
      awaited.join(); // the root is in another wait when the abandoned promise completes
    });

    assertEquals(
        listOf(edge(3, ROOT, COMPLETE)),
        PROFILING.edgesOfKind(COMPLETE),
        "only the promise the root waited for: " + PROFILING.edges());
  }

  @Test
  void allOfInputsCompletedAfterATimedOutGetEmitNoEdgesIntoTheWaiter() throws Exception {
    underRoot(() -> {
      Thread root = Thread.currentThread();
      AtomicBoolean timedOut = new AtomicBoolean();
      CompletableFuture<String> first = new CompletableFuture<>();
      CompletableFuture<String> second = new CompletableFuture<>();
      CompletableFuture<Void> both = CompletableFuture.allOf(first, second);
      CompletableFuture<String> awaited = new CompletableFuture<>();
      executor.submit(completeWhen(first, () -> timedOut.get() && parkedOn(root, awaited)));
      executor.submit(completeWhen(second, first::isDone));
      executor.submit(completeWhen(awaited, second::isDone));
      assertThrows(TimeoutException.class, () -> both.get(20, MILLISECONDS));
      timedOut.set(true);
      awaited.join();
    });

    assertEquals(
        new ArrayList<List<Long>>(),
        PROFILING.edgesOfKind(JOIN_AND),
        "the inputs completed after the wait ended: " + PROFILING.edges());
    assertEquals(listOf(edge(4, ROOT, COMPLETE)), PROFILING.edgesOfKind(COMPLETE));
  }

  @Test
  void pollingATimedGetEmitsOneEdgeAndKeepsOneDependent() throws Exception {
    int[] dependents = new int[1];
    underRoot(() -> {
      Thread root = Thread.currentThread();
      AtomicBoolean polled = new AtomicBoolean();
      CompletableFuture<String> promise = new CompletableFuture<>();
      // completing between two polls would reach no armed waiter: wait for the last, long get
      executor.submit(completeWhen(promise, () -> polled.get() && parkedOn(root, promise)));
      for (int i = 0; i < 5; i++) {
        assertThrows(TimeoutException.class, () -> promise.get(10, MILLISECONDS));
      }
      dependents[0] = promise.getNumberOfDependents();
      polled.set(true);
      promise.get(30, SECONDS);
    });

    assertEquals(1, dependents[0], "one Waiter for the polling task, not one per get");
    assertEquals(listOf(edge(2, ROOT, COMPLETE)), PROFILING.edgesOfKind(COMPLETE));
  }

  @Test
  void joinRunByTheWokenWaiterStillGetsTheEdgeFromTheCompleter() throws Exception {
    runUntilHeld(promise ->
        underRoot(() -> {
          Thread root = Thread.currentThread();
          executor.submit(completeWhen(promise, () -> parkedOn(root, promise)));
          promise.join();
          promise.releaseCompleter();
        }));

    assertEquals(
        listOf(edge(2, ROOT, COMPLETE)),
        PROFILING.edgesOfKind(COMPLETE),
        "edges: " + PROFILING.edges());
  }

  @Test
  void timedGetRunByTheWokenWaiterStillGetsTheEdgeFromTheCompleter() throws Exception {
    runUntilHeld(promise ->
        underRoot(() -> {
          Thread root = Thread.currentThread();
          executor.submit(completeWhen(promise, () -> parkedOn(root, promise)));
          promise.get(30, SECONDS);
          promise.releaseCompleter();
        }));

    assertEquals(
        listOf(edge(2, ROOT, COMPLETE)),
        PROFILING.edgesOfKind(COMPLETE),
        "edges: " + PROFILING.edges());
  }

  @Test
  void waiterRunByTheWokenRootWithNoTracedCompleterIsAnExternalInput() throws Exception {
    runUntilHeld(promise ->
        underRoot(() -> {
          Thread root = Thread.currentThread();
          Thread untraced =
              new Thread(completeWhen(promise, () -> parkedOn(root, promise)), "untraced");
          untraced.start();
          promise.join();
          promise.releaseCompleter();
          untraced.join();
        }));

    assertEquals(
        listOf(edge(0, ROOT, COMPLETE)),
        PROFILING.edgesOfKind(COMPLETE),
        "the root cannot be its own completer, and the real one is not traced: "
            + PROFILING.edges());
  }

  /**
   * Runs {@code scenario} on a fresh promise and trace until its completer was held in the hold
   * dependent, i.e. the woken root ran the Waiter ahead of it. The JDK wake-up races the completer
   * to that dependent, so an attempt where the root got there first is repeated; the test fails,
   * never passes vacuously, if no attempt is held.
   */
  private void runUntilHeld(HeldScenario scenario) throws Exception {
    for (int attempt = 0; attempt < MAX_HOLD_ATTEMPTS; attempt++) {
      PROFILING.reset();
      HeldPromise promise = new HeldPromise();
      scenario.run(promise);
      if (promise.completerWasHeld()) {
        return;
      }
    }
    fail("the woken root never ran the Waiter ahead of the completer in " + MAX_HOLD_ATTEMPTS);
  }

  interface HeldScenario {
    void run(HeldPromise promise) throws Exception;
  }

  private void underRoot(Body body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      body.run();
    }
    PROFILING.awaitSegmentsQuiet();
    root.finish();
  }

  interface Body {
    void run() throws Exception;
  }

  /**
   * Completes {@code promise} once {@code ready} holds. If it never does, the promise fails so the
   * waiter reports it instead of hanging.
   */
  private static Runnable completeWhen(CompletableFuture<String> promise, BooleanSupplier ready) {
    return () -> {
      try {
        spinUntil(ready);
        promise.complete("v");
      } catch (IllegalStateException e) {
        promise.completeExceptionally(e);
      }
    };
  }

  /**
   * Returns whether {@code waiter} is parked on {@code promise}, so completing it ends the wait.
   */
  private static boolean parkedOn(Thread waiter, CompletableFuture<?> promise) {
    Thread.State state = waiter.getState();
    return promise.getNumberOfDependents() > 0
        && (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING);
  }

  // yields instead of parking, so the wait itself is not a traced park of the thread under test
  private static void spinUntil(BooleanSupplier ready) {
    long deadline = System.nanoTime() + SECONDS.toNanos(30);
    while (!ready.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException("the ordering condition never held");
      }
      Thread.yield();
    }
  }

  private static List<Long> edge(int from, int to, byte kind) {
    List<Long> edge = new ArrayList<>();
    edge.add((long) from);
    edge.add((long) to);
    edge.add((long) kind);
    return edge;
  }

  @SafeVarargs
  private static <T> List<T> listOf(T... items) {
    List<T> out = new ArrayList<>();
    for (T item : items) {
      out.add(item);
    }
    return out;
  }

  /**
   * A promise whose completer stops in a dependent that sits between the wait's wake-up and the
   * Waiter: the JDK pops the waiter's wake-up first, so the woken root pops the Waiter itself while
   * the completer is held.
   */
  static final class HeldPromise extends CompletableFuture<String> {
    private final Thread root = Thread.currentThread();
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicReference<Thread> held = new AtomicReference<>();
    private final AtomicBoolean installed = new AtomicBoolean();

    @Override
    public CompletableFuture<String> whenComplete(BiConsumer<? super String, ? super Throwable> a) {
      CompletableFuture<String> stage = super.whenComplete(a);
      if (a.getClass().getName().endsWith("$Waiter") && installed.compareAndSet(false, true)) {
        super.whenComplete(new Hold());
      }
      return stage;
    }

    void releaseCompleter() {
      release.countDown();
    }

    boolean completerWasHeld() {
      return held.get() != null;
    }

    private final class Hold
        implements BiConsumer<String, Throwable>, SkipCompletableFutureContextCapture {
      @Override
      public void accept(String value, Throwable error) {
        if (Thread.currentThread() != root) {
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
