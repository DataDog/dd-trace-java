package completablefuture;

import static datadog.trace.agent.test.scopediag.ScopeDiagnosticsCheck.ACTIVATE_AFTER_RESOLVE;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.JOIN_AND;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.JOIN_OR;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.READY_KNOWN;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.scopediag.TrackScopeContinuations;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class CompletableFutureLogicalTaskForkedTest extends AbstractInstrumentationTest {
  private final RecordingSink sink = new RecordingSink();
  // typed Object: test class signatures must not name bootstrap classes
  private Object engine;
  private ExecutorService executor;
  private ExecutorService stageExecutor;

  @BeforeEach
  void installEngine() {
    assertTrue(LogicalTasks.CONFIGURED);
    LogicalTasks installed = new LogicalTasks(sink, 1.0, 2000, SECONDS.toNanos(60));
    LogicalTasks.install(installed);
    engine = installed;
    AtomicInteger threads = new AtomicInteger();
    executor =
        Executors.newFixedThreadPool(
            4, r -> new Thread(r, "cpa-pool-" + threads.incrementAndGet()));
    stageExecutor =
        Executors.newFixedThreadPool(
            2, r -> new Thread(r, "stage-pool-" + threads.incrementAndGet()));
  }

  @AfterEach
  void uninstallEngine() {
    LogicalTasks.uninstall((LogicalTasks) engine);
    executor.shutdownNow();
    stageExecutor.shutdownNow();
  }

  @Test
  void asyncStageGetsOneTaskAndACompleteEdgeFromItsSource() throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<String> supplied = CompletableFuture.supplyAsync(await(release), executor);
      CompletableFuture<Integer> applied = supplied.thenApplyAsync(String::length, executor);
      release.countDown();
      return applied;
    });

    assertEquals(2, sink.edgesOfKind(FORK).size(), "one task per stage, none twice");
    assertEquals(edge(1, 2, FORK), sink.edgesOfKind(FORK).get(0));
    assertEquals(edge(1, 3, FORK), sink.edgesOfKind(FORK).get(1));
    assertEquals(listOf(edge(2, 3, COMPLETE)), sink.edgesOfKind(COMPLETE));
    assertEquals(setOf(2, 3), sink.segmentTaskIds());
    assertTrue(
        sink.taskTypes.contains(
            CompletableFutureLogicalTaskForkedTest.class.getName() + "$$Lambda"));
    assertTrue(sink.poolIds.contains("cpa-pool-"));
  }

  @Test
  void allOfJoinsEveryInputIntoTheDependentStage() throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<?>[] inputs = {
        CompletableFuture.supplyAsync(await(release), executor),
        CompletableFuture.supplyAsync(await(release), executor),
        CompletableFuture.supplyAsync(await(release), executor)
      };
      CompletableFuture<String> joined =
          CompletableFuture.allOf(inputs).thenApplyAsync(ignored -> "done", executor);
      release.countDown();
      return joined;
    });

    assertEquals(4, sink.edgesOfKind(FORK).size(), "relays of allOf are not tasks");
    assertEquals(
        listOf(edge(2, 5, JOIN_AND), edge(3, 5, JOIN_AND), edge(4, 5, JOIN_AND)),
        sink.edgesOfKind(JOIN_AND));
    assertTrue(sink.edgesOfKind(COMPLETE).isEmpty());
  }

  @Test
  void anyOfJoinsEveryInputAsAnOrJoin() throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<String> first = CompletableFuture.supplyAsync(await(release), executor);
      CompletableFuture<String> second = CompletableFuture.supplyAsync(await(release), executor);
      CompletableFuture<String> joined =
          CompletableFuture.anyOf(first, second).thenApplyAsync(String::valueOf, executor);
      release.countDown();
      return joined;
    });

    assertEquals(listOf(edge(2, 4, JOIN_OR), edge(3, 4, JOIN_OR)), sink.edgesOfKind(JOIN_OR));
    assertEquals(3, sink.edgesOfKind(FORK).size());
  }

  @Test
  void thenCombineJoinsBothInputs() throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<String> left = CompletableFuture.supplyAsync(await(release), executor);
      CompletableFuture<String> right = CompletableFuture.supplyAsync(await(release), executor);
      CompletableFuture<String> combined = left.thenCombineAsync(right, String::concat, executor);
      release.countDown();
      return combined;
    });

    assertEquals(listOf(edge(2, 4, JOIN_AND), edge(3, 4, JOIN_AND)), sink.edgesOfKind(JOIN_AND));
    assertEquals(3, sink.edgesOfKind(FORK).size());
  }

  @Test
  void alreadyCompletedInputIsAnExternalInput() throws Exception {
    underRoot(
        () -> CompletableFuture.completedFuture("x").thenApplyAsync(String::length, executor));

    assertEquals(listOf(edge(1, 2, FORK)), sink.edgesOfKind(FORK));
    assertEquals(listOf(edge(0, 2, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  @Test
  void applicationCompletedFutureNamesItsCompleter() throws Exception {
    underRoot(() -> {
      CompletableFuture<String> promise = new CompletableFuture<>();
      CompletableFuture<Integer> applied = promise.thenApplyAsync(String::length, executor);
      assertTrue(sink.edgesOfKind(COMPLETE).isEmpty(), "the completer is not known yet");
      promise.complete("value");
      return applied;
    });

    assertEquals(listOf(edge(1, 2, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  @Test
  void cancelledFutureReleasesItsWaitingDependents() throws Exception {
    underRoot(() -> {
      CompletableFuture<String> promise = new CompletableFuture<>();
      CompletableFuture<Integer> applied = promise.thenApplyAsync(String::length, executor);
      promise.cancel(false);
      return applied.handleAsync((value, error) -> error, executor);
    });

    // the handle stage (task 3) adds its own COMPLETE edge from task 2
    assertEquals(listOf(edge(1, 2, COMPLETE), edge(2, 3, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  @Test
  void inputCompletedByAJdkInternalPathStillGetsItsEdge() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    // supplied outside any trace: no producer, and AsyncSupply completes it internally
    CompletableFuture<String> shared = CompletableFuture.supplyAsync(await(release), executor);

    underRoot(() -> {
      CompletableFuture<Integer> applied = shared.thenApplyAsync(String::length, executor);
      release.countDown();
      return applied;
    });

    assertEquals(listOf(edge(1, 2, FORK)), sink.edgesOfKind(FORK));
    assertEquals(listOf(edge(0, 2, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  @Test
  void composeOfACompletedFutureWaitsForTheReturnedFuture() throws Exception {
    underRoot(() -> {
      CompletableFuture<String> promise = new CompletableFuture<>();
      // the compose callback runs inline, and a UniRelay completes the result from the promise
      CompletableFuture<String> composed =
          CompletableFuture.completedFuture("x").thenCompose(x -> promise);
      CompletableFuture<Integer> applied = composed.thenApplyAsync(String::length, executor);
      promise.complete("value");
      return applied;
    });

    assertEquals(listOf(edge(1, 2, FORK)), sink.edgesOfKind(FORK));
    assertEquals(listOf(edge(1, 2, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  @Test
  void composeEdgeComesFromTheProducerOfTheReturnedFuture() throws Exception {
    CountDownLatch releaseFirst = new CountDownLatch(1);
    CountDownLatch releaseInner = new CountDownLatch(1);
    AtomicReference<CompletableFuture<String>> inner = new AtomicReference<>();

    underRoot(() -> {
      CompletableFuture<Integer> applied =
          CompletableFuture.supplyAsync(await(releaseFirst), executor)
              .thenCompose(x -> {
                inner.set(CompletableFuture.supplyAsync(await(releaseInner), executor));
                return inner.get();
              })
              .thenApplyAsync(String::length, executor);
      releaseFirst.countDown();
      // release the inner supplier once thenCompose relays its result from the inner future
      long deadline = System.nanoTime() + SECONDS.toNanos(10);
      while ((inner.get() == null || inner.get().getNumberOfDependents() == 0)
          && System.nanoTime() < deadline) {
        Thread.yield();
      }
      releaseInner.countDown();
      return applied;
    });

    // tasks: 2 first supplier, 3 compose callback, 4 thenApplyAsync, 5 inner supplier
    assertEquals(
        listOf(edge(1, 2, FORK), edge(1, 3, FORK), edge(1, 4, FORK), edge(3, 5, FORK)),
        sink.edgesOfKind(FORK));
    assertEquals(listOf(edge(2, 3, COMPLETE), edge(5, 4, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  @Test
  void allOfWaitsForAPendingInputWithoutProducer() throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<String> promise = new CompletableFuture<>();
      CompletableFuture<String> joined =
          CompletableFuture.allOf(CompletableFuture.supplyAsync(await(release), executor), promise)
              .thenApplyAsync(ignored -> "done", executor);
      release.countDown();
      promise.complete("late");
      return joined;
    });

    // the promise is completed by the root task, after the join was built
    assertEquals(listOf(edge(2, 3, JOIN_AND), edge(1, 3, JOIN_AND)), sink.edgesOfKind(JOIN_AND));
  }

  @Test
  void nestedAllOfJoinsTheInnerInputs() throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<Void> inner =
          CompletableFuture.allOf(
              CompletableFuture.supplyAsync(await(release), executor),
              CompletableFuture.supplyAsync(await(release), executor));
      CompletableFuture<String> joined =
          CompletableFuture.allOf(inner, CompletableFuture.supplyAsync(await(release), executor))
              .thenApplyAsync(ignored -> "done", executor);
      release.countDown();
      return joined;
    });

    assertEquals(
        listOf(edge(2, 5, JOIN_AND), edge(3, 5, JOIN_AND), edge(4, 5, JOIN_AND)),
        sink.edgesOfKind(JOIN_AND));
  }

  @Test
  void allOfBeyondTheRememberedInputsStillGetsOneEdgePerInput() throws Exception {
    int inputs = 300; // above the inputs a join remembers
    underRoot(() -> {
      CompletableFuture<?>[] done = new CompletableFuture<?>[inputs];
      for (int i = 0; i < inputs; i++) {
        done[i] = CompletableFuture.completedFuture(i);
      }
      return CompletableFuture.allOf(done).thenApplyAsync(ignored -> "done", executor);
    });

    List<List<Long>> joins = sink.edgesOfKind(JOIN_AND);
    assertEquals(inputs, joins.size());
    assertTrue(joins.stream().allMatch(e -> e.get(0) == 0L && e.get(1) == 2L));
  }

  @Test
  @TrackScopeContinuations(
      disabledChecks = ACTIVATE_AFTER_RESOLVE,
      reason =
          "dd-trace's designed relay race: two threads fire the same allOf relay and the loser's"
              + " resume is a no-op")
  void allOfOverTheChildCapJoinsTheSummaryTaskOncePerInputTask() throws Exception {
    int inputs = 300; // the task starting them records 256 children, the other 44 share a summary
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<CompletableFuture<?>[]> starting =
          CompletableFuture.supplyAsync(
              () -> {
                CompletableFuture<?>[] started = new CompletableFuture<?>[inputs];
                for (int i = 0; i < inputs; i++) {
                  started[i] = CompletableFuture.supplyAsync(await(release), executor);
                }
                return started;
              },
              executor);
      CompletableFuture<String> joined =
          CompletableFuture.allOf(starting.join()).thenApplyAsync(ignored -> "done", executor);
      release.countDown();
      return joined;
    });

    // tasks: 1 root, 2 the starter, 3-258 its recorded children, 259 their summary, 260 the stage
    List<List<Long>> joins = sink.edgesOfKind(JOIN_AND);
    assertEquals(257, joins.size(), "one edge per input task, the summary's once");
    assertEquals(1, joins.stream().filter(e -> e.equals(edge(259, 260, JOIN_AND))).count());
    assertTrue(joins.stream().noneMatch(e -> e.get(0) == 0L), "no input is external");
  }

  @Test
  void deferredAsyncStageIsReadyWhenDispatchedAndRunsOnlyOnItsPool() throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<Integer> applied =
          CompletableFuture.supplyAsync(await(release), executor)
              .thenApplyAsync(String::length, stageExecutor);
      release.countDown();
      return applied;
    });

    List<long[]> supplier = sink.segmentsOf(2);
    List<long[]> stage = sink.segmentsOf(3);
    assertEquals(1, supplier.size());
    assertEquals(1, stage.size(), "claiming the stage on the supplier thread is no segment");
    assertEquals("stage-pool-", sink.poolOf(3));
    // ready when the completing supplier dispatched it, not when it was registered
    long ready = stage.get(0)[0];
    assertTrue(ready > supplier.get(0)[1], "ready " + ready + " after the supplier started");
    assertTrue(ready < stage.get(0)[1], "ready " + ready + " before the stage started");
    assertEquals(READY_KNOWN, stage.get(0)[4], "a dispatched stage's readiness is known");
    assertTrue(supplier.get(0)[0] != 0, "a supplier is dispatched when it is created");
    assertEquals(READY_KNOWN, supplier.get(0)[4], "submitting to an executor makes it ready");
  }

  @Test
  void inlineStageHasUnknownReadiness() throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<Integer> applied =
          CompletableFuture.supplyAsync(await(release), executor).thenApply(String::length);
      release.countDown();
      return applied;
    });

    List<long[]> stage = sink.segmentsOf(3);
    assertEquals(1, stage.size());
    assertEquals(0, stage.get(0)[0], "an inline stage waits on its input, not in a queue");
    assertEquals(0, stage.get(0)[4], "without READY_KNOWN");
  }

  @Test
  void unsampledTraceGetsNoEdges() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    CompletableFuture<?>[] inputs = {
      CompletableFuture.supplyAsync(await(release), executor),
      CompletableFuture.supplyAsync(await(release), executor)
    };
    CompletableFuture<String> joined =
        CompletableFuture.allOf(inputs).thenApplyAsync(ignored -> "done", executor);
    release.countDown();
    joined.get(10, SECONDS);

    assertTrue(sink.edges.isEmpty());
    assertTrue(sink.segmentTaskIds().isEmpty());
  }

  @Test
  void threadOutsideTheLiveSampledTraceSkipsTheContextLookup() throws Exception {
    LogicalTasks.uninstall((LogicalTasks) engine);
    AgentSpan unsampled = startSpan("test", "unsampled.op"); // no engine: its trace is unsampled
    LogicalTasks.install((LogicalTasks) engine);
    AgentSpan root = startSpan("test", "root.op");
    AtomicInteger lookups = new AtomicInteger();
    LogicalTasks.countCurrentTaskLookups(lookups);
    try (ContextScope ignored = activateSpan(root)) {
      assertTrue(LogicalTasks.hasLiveTraces());
      runOnThread(this::useEveryCombinator);
      Object unsampledSpan = unsampled; // a lambda capturing AgentSpan names it in its signature
      runOnThread(() -> {
        try (ContextScope traced = activateSpan((AgentSpan) unsampledSpan)) {
          useEveryCombinator();
        }
      });
      assertEquals(0, lookups.get(), "no context lookup outside the sampled trace");
      assertTrue(sink.edges.isEmpty());
      assertTrue(sink.segmentTaskIds().isEmpty());

      CompletableFuture<Integer> pending = new CompletableFuture<>();
      pending.thenApply(x -> x + 1); // a stage on a done source would run inline, with no lookup
      assertTrue(lookups.get() > 0, "the thread of the sampled trace still looks its task up");
      pending.complete(1);
    } finally {
      LogicalTasks.countCurrentTaskLookups(null);
      root.finish();
      unsampled.finish();
    }
  }

  @Test
  void nonAsyncStageOnDoneInputsSkipsTheContextLookup() {
    CompletableFuture<Integer> done = CompletableFuture.completedFuture(1);
    CompletableFuture<Integer> pending = new CompletableFuture<>();
    AgentSpan root = startSpan("test", "root.op");
    AtomicInteger lookups = new AtomicInteger();
    try (ContextScope ignored = activateSpan(root)) {
      LogicalTasks.countCurrentTaskLookups(lookups);
      assertInlineWithoutLookup(lookups, "thenApply", () -> done.thenApply(x -> x));
      assertInlineWithoutLookup(lookups, "thenAccept", () -> done.thenAccept(x -> {}));
      assertInlineWithoutLookup(lookups, "thenRun", () -> done.thenRun(() -> {}));
      assertInlineWithoutLookup(lookups, "handle", () -> done.handle((x, e) -> x));
      assertInlineWithoutLookup(lookups, "whenComplete", () -> done.whenComplete((x, e) -> {}));
      assertInlineWithoutLookup(lookups, "thenCombine", () -> done.thenCombine(done, Integer::sum));
      assertInlineWithoutLookup(
          lookups, "thenAcceptBoth", () -> done.thenAcceptBoth(done, (x, y) -> {}));
      assertInlineWithoutLookup(lookups, "runAfterBoth", () -> done.runAfterBoth(done, () -> {}));
      assertInlineWithoutLookup(
          lookups, "applyToEither, done source", () -> done.applyToEither(pending, x -> x));
      assertInlineWithoutLookup(
          lookups, "applyToEither, done other", () -> pending.applyToEither(done, x -> x));
      assertInlineWithoutLookup(
          lookups, "acceptEither, done source", () -> done.acceptEither(pending, x -> {}));
      assertInlineWithoutLookup(
          lookups, "acceptEither, done other", () -> pending.acceptEither(done, x -> {}));
      assertInlineWithoutLookup(
          lookups, "runAfterEither, done source", () -> done.runAfterEither(pending, () -> {}));
      assertInlineWithoutLookup(
          lookups, "runAfterEither, done other", () -> pending.runAfterEither(done, () -> {}));
    } finally {
      LogicalTasks.countCurrentTaskLookups(null);
      root.finish();
    }
    assertTrue(sink.edges.isEmpty(), "an inline stage has no task, so no edge");
    assertTrue(sink.segmentTaskIds().isEmpty());
  }

  private static void assertInlineWithoutLookup(
      AtomicInteger lookups, String combinator, Supplier<CompletableFuture<?>> call) {
    lookups.set(0);
    assertTrue(call.get().isDone(), combinator + " ran inline");
    assertEquals(0, lookups.get(), combinator + " on done inputs looks no task up");
  }

  @ParameterizedTest
  @ValueSource(strings = {"thenApply", "thenAccept", "thenRun", "handle", "whenComplete"})
  void nonAsyncStageOnAPendingSourceKeepsItsCompleteEdge(String combinator) throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<String> supplied = CompletableFuture.supplyAsync(await(release), executor);
      CompletableFuture<?> stage = uniStage(supplied, combinator);
      release.countDown();
      return stage;
    });

    assertEquals(listOf(edge(1, 2, FORK), edge(1, 3, FORK)), sink.edgesOfKind(FORK));
    assertEquals(listOf(edge(2, 3, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  @ParameterizedTest
  @CsvSource({
    "thenCombine, true",
    "thenCombine, false",
    "thenAcceptBoth, true",
    "thenAcceptBoth, false",
    "runAfterBoth, true",
    "runAfterBoth, false"
  })
  void bothStageWithOnePendingInputKeepsBothJoinEdges(String combinator, boolean sourcePending)
      throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<String> supplied = CompletableFuture.supplyAsync(await(release), executor);
      CompletableFuture<String> done = CompletableFuture.completedFuture("d");
      CompletableFuture<?> stage =
          sourcePending
              ? bothStage(supplied, done, combinator)
              : bothStage(done, supplied, combinator);
      release.countDown();
      return stage;
    });

    assertEquals(listOf(edge(1, 2, FORK), edge(1, 3, FORK)), sink.edgesOfKind(FORK));
    assertEquals(
        sourcePending
            ? listOf(edge(2, 3, JOIN_AND), edge(0, 3, JOIN_AND))
            : listOf(edge(0, 3, JOIN_AND), edge(2, 3, JOIN_AND)),
        sink.edgesOfKind(JOIN_AND));
  }

  @ParameterizedTest
  @ValueSource(strings = {"applyToEither", "acceptEither", "runAfterEither"})
  void eitherStageOnPendingInputsKeepsTheExternalEdgeOfAForeignStage(String combinator)
      throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<String> supplied = CompletableFuture.supplyAsync(await(release), executor);
      CompletionStage<String> foreign = foreignStage(new CompletableFuture<>());
      CompletableFuture<?> stage = eitherStage(supplied, foreign, combinator);
      release.countDown();
      return stage;
    });

    assertEquals(listOf(edge(1, 2, FORK), edge(1, 3, FORK)), sink.edgesOfKind(FORK));
    assertEquals(listOf(edge(2, 3, JOIN_OR), edge(0, 3, JOIN_OR)), sink.edgesOfKind(JOIN_OR));
  }

  @ParameterizedTest
  @ValueSource(strings = {"thenCombine", "thenAcceptBoth", "runAfterBoth"})
  void bothStageOnADoneSubclassWithAPendingViewKeepsItsEdges(String combinator) throws Exception {
    DoneWithPendingView other = new DoneWithPendingView();

    underRoot(() -> {
      CompletableFuture<?> stage =
          bothStage(CompletableFuture.completedFuture("x"), other, combinator);
      assertFalse(stage.isDone(), "the JDK waits on the pending view");
      other.view.complete("v");
      return stage;
    });

    assertEquals(listOf(edge(1, 2, FORK)), sink.edgesOfKind(FORK));
    assertEquals(listOf(edge(0, 2, JOIN_AND), edge(0, 2, JOIN_AND)), sink.edgesOfKind(JOIN_AND));
  }

  @ParameterizedTest
  @ValueSource(strings = {"applyToEither", "acceptEither", "runAfterEither"})
  void eitherStageOnADoneSubclassWithAPendingViewKeepsItsEdges(String combinator) throws Exception {
    DoneWithPendingView other = new DoneWithPendingView();

    underRoot(() -> {
      CompletableFuture<?> stage = eitherStage(new CompletableFuture<>(), other, combinator);
      assertFalse(stage.isDone(), "the JDK waits on the pending view");
      other.view.complete("v");
      return stage;
    });

    assertEquals(listOf(edge(1, 2, FORK)), sink.edgesOfKind(FORK));
    // the pending source never completes, so only the done subclass has an edge
    assertEquals(listOf(edge(0, 2, JOIN_OR)), sink.edgesOfKind(JOIN_OR));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "thenApplyAsync",
        "thenAcceptAsync",
        "thenRunAsync",
        "handleAsync",
        "whenCompleteAsync",
        "thenCombineAsync",
        "thenAcceptBothAsync",
        "runAfterBothAsync",
        "applyToEitherAsync",
        "acceptEitherAsync",
        "runAfterEitherAsync"
      })
  void asyncStageOnDoneInputsIsStillATaskWithItsEdges(String combinator) throws Exception {
    underRoot(() -> asyncStage(CompletableFuture.completedFuture("x"), combinator));

    assertEquals(listOf(edge(1, 2, FORK)), sink.edgesOfKind(FORK));
    byte kind =
        combinator.contains("Both") || combinator.contains("Combine")
            ? JOIN_AND
            : combinator.contains("Either") ? JOIN_OR : COMPLETE;
    List<List<Long>> expected =
        kind == COMPLETE ? listOf(edge(0, 2, kind)) : listOf(edge(0, 2, kind), edge(0, 2, kind));
    assertEquals(expected, sink.edgesOfKind(kind));
  }

  @Test
  void sourceCompletedDuringAUniStageCallStillGivesTheStageItsEdge() throws Exception {
    assumeTrue(hasNewIncompleteFuture(), "JDK 8 has no hook between the entry and the push");
    CompletesWhileBuildingAStage source = new CompletesWhileBuildingAStage();

    underRoot(() -> source.thenApply(String::length));

    assertTrue(source.pendingWhenBuilt, "pending at entry, done before the stage was pushed");
    assertEquals(listOf(edge(1, 2, FORK)), sink.edgesOfKind(FORK));
    assertEquals(listOf(edge(0, 2, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  @Test
  void sourceCompletedDuringAnEitherStageCallStillGivesTheStageItsEdge() throws Exception {
    assumeTrue(hasNewIncompleteFuture(), "JDK 8 has no hook between the entry and the push");
    CompletesWhileBuildingAStage source = new CompletesWhileBuildingAStage();

    underRoot(() -> source.applyToEither(new CompletableFuture<>(), String::length));

    assertTrue(source.pendingWhenBuilt, "pending at entry, done before the stage was pushed");
    assertEquals(listOf(edge(1, 2, FORK)), sink.edgesOfKind(FORK));
    assertEquals(listOf(edge(0, 2, JOIN_OR)), sink.edgesOfKind(JOIN_OR));
  }

  @Test
  void sourceCompletedConcurrentlyWithTheCallGivesEveryStageTaskItsEdge() throws Exception {
    // under the 256 children a task records: later stages run inline in the root
    int rounds = 250;
    AtomicReference<CompletableFuture<String>> toComplete = new AtomicReference<>();
    AtomicBoolean stop = new AtomicBoolean();
    // started outside the trace: its completions name no task (0)
    Thread completer =
        new Thread(
            () -> {
              while (!stop.get()) {
                CompletableFuture<String> source = toComplete.get();
                if (source != null) {
                  spin(ThreadLocalRandom.current().nextInt(64));
                  source.complete("v");
                  toComplete.set(null);
                }
              }
            },
            "racing-completer");
    completer.start();
    AtomicInteger inline = new AtomicInteger();
    try {
      underRoot(() -> {
        CompletableFuture<Integer> last = null;
        for (int i = 0; i < rounds; i++) {
          CompletableFuture<String> source = new CompletableFuture<>();
          toComplete.set(source);
          spin(ThreadLocalRandom.current().nextInt(64));
          boolean doneAtEntry = source.isDone();
          last = source.thenApply(String::length);
          if (doneAtEntry) {
            inline.incrementAndGet();
          }
          while (toComplete.get() != null) {
            Thread.yield();
          }
        }
        return last;
      });
    } finally {
      stop.set(true);
      completer.join(SECONDS.toMillis(10));
    }

    Set<Long> stageTasks = new HashSet<>();
    for (List<Long> fork : sink.edgesOfKind(FORK)) {
      stageTasks.add(fork.get(1));
    }
    List<Long> completed = new ArrayList<>();
    for (List<Long> complete : sink.edgesOfKind(COMPLETE)) {
      assertEquals(0L, (long) complete.get(0), "the completer runs no task");
      completed.add(complete.get(1));
    }
    assertTrue(inline.get() > 0, "some sources were done at entry");
    assertTrue(stageTasks.size() > 0, "some stages were pushed on a pending source");
    assertEquals(stageTasks.size(), completed.size(), "one COMPLETE edge per stage task");
    assertEquals(stageTasks, new HashSet<>(completed));
  }

  private static void spin(int iterations) {
    for (int i = 0; i < iterations; i++) {
      Thread.yield();
    }
  }

  private static boolean hasNewIncompleteFuture() {
    try {
      CompletableFuture.class.getMethod("newIncompleteFuture");
      return true;
    } catch (NoSuchMethodException e) {
      return false;
    }
  }

  private static CompletableFuture<?> uniStage(
      CompletableFuture<String> source, String combinator) {
    switch (combinator) {
      case "thenApply":
        return source.thenApply(String::length);
      case "thenAccept":
        return source.thenAccept(value -> {});
      case "thenRun":
        return source.thenRun(() -> {});
      case "handle":
        return source.handle((value, error) -> value);
      case "whenComplete":
        return source.whenComplete((value, error) -> {});
      default:
        throw new IllegalArgumentException(combinator);
    }
  }

  private static CompletableFuture<?> bothStage(
      CompletableFuture<String> source, CompletionStage<String> other, String combinator) {
    switch (combinator) {
      case "thenCombine":
        return source.thenCombine(other, String::concat);
      case "thenAcceptBoth":
        return source.thenAcceptBoth(other, (left, right) -> {});
      case "runAfterBoth":
        return source.runAfterBoth(other, () -> {});
      default:
        throw new IllegalArgumentException(combinator);
    }
  }

  private static CompletableFuture<?> eitherStage(
      CompletableFuture<String> source, CompletionStage<String> other, String combinator) {
    switch (combinator) {
      case "applyToEither":
        return source.applyToEither(other, String::length);
      case "acceptEither":
        return source.acceptEither(other, value -> {});
      case "runAfterEither":
        return source.runAfterEither(other, () -> {});
      default:
        throw new IllegalArgumentException(combinator);
    }
  }

  private CompletableFuture<?> asyncStage(CompletableFuture<String> done, String combinator) {
    CompletableFuture<String> other = CompletableFuture.completedFuture("y");
    switch (combinator) {
      case "thenApplyAsync":
        return done.thenApplyAsync(String::length, executor);
      case "thenAcceptAsync":
        return done.thenAcceptAsync(value -> {}, executor);
      case "thenRunAsync":
        return done.thenRunAsync(() -> {}, executor);
      case "handleAsync":
        return done.handleAsync((value, error) -> value, executor);
      case "whenCompleteAsync":
        return done.whenCompleteAsync((value, error) -> {}, executor);
      case "thenCombineAsync":
        return done.thenCombineAsync(other, String::concat, executor);
      case "thenAcceptBothAsync":
        return done.thenAcceptBothAsync(other, (left, right) -> {}, executor);
      case "runAfterBothAsync":
        return done.runAfterBothAsync(other, () -> {}, executor);
      case "applyToEitherAsync":
        return done.applyToEitherAsync(other, String::length, executor);
      case "acceptEitherAsync":
        return done.acceptEitherAsync(other, value -> {}, executor);
      case "runAfterEitherAsync":
        return done.runAfterEitherAsync(other, () -> {}, executor);
      default:
        throw new IllegalArgumentException(combinator);
    }
  }

  /** A {@code CompletionStage} that is no {@code CompletableFuture}, backed by {@code backing}. */
  @SuppressWarnings("unchecked")
  private static CompletionStage<String> foreignStage(CompletableFuture<String> backing) {
    return (CompletionStage<String>)
        Proxy.newProxyInstance(
            CompletableFutureLogicalTaskForkedTest.class.getClassLoader(),
            new Class<?>[] {CompletionStage.class},
            (proxy, method, args) -> {
              switch (method.getName()) {
                case "toCompletableFuture":
                  return backing;
                case "hashCode":
                  return System.identityHashCode(proxy);
                case "equals":
                  return proxy == args[0];
                case "toString":
                  return "foreign stage";
                default:
                  throw new UnsupportedOperationException(method.getName());
              }
            });
  }

  /** A done future that hands the JDK a pending one, so a stage on it is not inline. */
  static final class DoneWithPendingView extends CompletableFuture<String> {
    final CompletableFuture<String> view = new CompletableFuture<>();

    DoneWithPendingView() {
      complete("done");
    }

    @Override
    public CompletableFuture<String> toCompletableFuture() {
      return view;
    }
  }

  /**
   * Completes itself in {@code newIncompleteFuture}, which JDK 9+ calls after reading the source's
   * result and before pushing the stage: the stage is built on a source done before it returns.
   */
  static final class CompletesWhileBuildingAStage extends CompletableFuture<String> {
    volatile boolean pendingWhenBuilt;

    // no @Override: the method is absent from the JDK 8 API
    public <U> CompletableFuture<U> newIncompleteFuture() {
      pendingWhenBuilt = !isDone();
      complete("v");
      return new CompletableFuture<>();
    }
  }

  private void useEveryCombinator() {
    CompletableFuture<Integer> done = CompletableFuture.completedFuture(1);
    CompletableFuture<Integer> pending = new CompletableFuture<>();
    CompletableFuture<Integer> applied = pending.thenApply(x -> x + 1);
    CompletableFuture<Integer> combined = pending.thenCombine(done, Integer::sum);
    CompletableFuture<Integer> either = pending.applyToEither(new CompletableFuture<>(), x -> x);
    CompletableFuture<Integer> composed = pending.thenCompose(x -> done);
    CompletableFuture<Void> all = CompletableFuture.allOf(pending, done);
    CompletableFuture<Object> any = CompletableFuture.anyOf(pending, new CompletableFuture<>());
    CompletableFuture<Integer> supplied =
        CompletableFuture.supplyAsync(() -> 2, executor).thenApplyAsync(x -> x, executor);
    done.thenApply(x -> x + 1).join();
    executor.execute(() -> pending.complete(1)); // join below may wait on a pending future
    assertEquals(2, (int) applied.join());
    assertEquals(2, (int) combined.join());
    assertEquals(1, (int) either.join());
    assertEquals(1, (int) composed.join());
    all.join();
    assertEquals(1, any.join());
    assertEquals(2, (int) supplied.join());
  }

  @Test
  @TrackScopeContinuations(
      disabledChecks = ACTIVATE_AFTER_RESOLVE,
      reason =
          "dd-trace's designed relay race: two threads fire the same allOf relay and the loser's"
              + " resume is a no-op")
  void fanOutPastTheChildCapEmitsNoSelfEdge() throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      List<CompletableFuture<String>> merged = new ArrayList<>();
      for (int i = 0; i < 200; i++) {
        merged.add(CompletableFuture.supplyAsync(await(release), executor).thenApply(v -> v));
      }
      CompletableFuture<String> joined =
          CompletableFuture.allOf(merged.toArray(new CompletableFuture<?>[0]))
              .thenApplyAsync(ignored -> "done", executor);
      release.countDown();
      return joined;
    });

    assertEquals(
        257, sink.edgesOfKind(FORK).size(), "later children share one summary task under the root");
    List<List<Long>> selfEdges = new ArrayList<>();
    for (byte kind : new byte[] {COMPLETE, JOIN_AND, JOIN_OR}) {
      for (List<Long> e : sink.edgesOfKind(kind)) {
        if (e.get(0).equals(e.get(1))) {
          selfEdges.add(e);
        }
      }
    }
    assertEquals(listOf(), selfEdges, "summary members completing each other link no two tasks");
    assertFalse(sink.edgesOfKind(COMPLETE).isEmpty(), "recorded stages keep their inputs");
  }

  @Test
  void exceptionallyStageGetsACompleteEdgeFromItsSource() throws Exception {
    CountDownLatch release = new CountDownLatch(1);

    underRoot(() -> {
      CompletableFuture<String> supplied = CompletableFuture.supplyAsync(await(release), executor);
      CompletableFuture<String> recovered = supplied.exceptionally(error -> "fallback");
      release.countDown();
      return recovered;
    });

    assertEquals(listOf(edge(1, 2, FORK), edge(1, 3, FORK)), sink.edgesOfKind(FORK));
    assertEquals(listOf(edge(2, 3, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  @Test
  void exceptionallyAsyncStageGetsACompleteEdgeFromItsSource() throws Exception {
    Method exceptionallyAsync = jdk12Method("exceptionallyAsync", Function.class, Executor.class);
    assumeTrue(exceptionallyAsync != null, "exceptionallyAsync needs JDK 12+");
    CountDownLatch release = new CountDownLatch(1);
    Function<Throwable, String> fallback = error -> "fallback";

    underRoot(() -> {
      CompletableFuture<String> supplied = CompletableFuture.supplyAsync(await(release), executor);
      CompletableFuture<String> recovered =
          invoke(exceptionallyAsync, supplied, fallback, stageExecutor);
      release.countDown();
      return recovered;
    });

    assertEquals(listOf(edge(1, 2, FORK), edge(1, 3, FORK)), sink.edgesOfKind(FORK));
    assertEquals(listOf(edge(2, 3, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  /**
   * Micronaut's execution flow: an onErrorResume ({@code exceptionallyCompose}) then an onComplete
   * ({@code whenComplete}) stage, registered at request start on a promise that a task completes
   * later and run inline by it. Each stage's input edge names the task that completed that input.
   */
  @Test
  void flowRegisteredEarlyGetsEdgesFromTheTaskThatCompletesItsInput() throws Exception {
    Method exceptionallyCompose = jdk12Method("exceptionallyCompose", Function.class);
    assumeTrue(exceptionallyCompose != null, "exceptionallyCompose needs JDK 12+");
    CountDownLatch release = new CountDownLatch(1);
    Function<Throwable, CompletionStage<String>> resume =
        error -> CompletableFuture.completedFuture("fallback");

    underRoot(() -> {
      CompletableFuture<String> controller = new CompletableFuture<>();
      CompletableFuture<String> resumed = invoke(exceptionallyCompose, controller, resume);
      CompletableFuture<String> written = resumed.whenComplete((value, error) -> {});
      CompletableFuture.runAsync(() -> controller.complete(await(release).get()), executor);
      release.countDown();
      return written;
    });

    // tasks: 2 onErrorResume, 3 onComplete, 4 the runnable that completes the controller
    assertEquals(
        listOf(edge(1, 2, FORK), edge(1, 3, FORK), edge(1, 4, FORK)), sink.edgesOfKind(FORK));
    assertEquals(listOf(edge(4, 2, COMPLETE), edge(2, 3, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  private static Method jdk12Method(String name, Class<?>... parameterTypes) {
    try {
      return CompletableFuture.class.getMethod(name, parameterTypes);
    } catch (NoSuchMethodException e) {
      return null;
    }
  }

  @SuppressWarnings("unchecked")
  private static CompletableFuture<String> invoke(
      Method method, CompletableFuture<String> source, Object... args) {
    try {
      return (CompletableFuture<String>) method.invoke(source, args);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(method.getName(), e);
    }
  }

  private static void runOnThread(Runnable body) throws Exception {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread thread =
        new Thread(
            () -> {
              try {
                body.run();
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            "outside-sampled-trace");
    thread.start();
    thread.join(SECONDS.toMillis(10));
    if (failure.get() != null) {
      throw new AssertionError("thread failed", failure.get());
    }
    assertFalse(thread.isAlive(), "thread finished");
  }

  private void underRoot(Supplier<CompletableFuture<?>> body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    CompletableFuture<?> result;
    try (ContextScope ignored = activateSpan(root)) {
      result = body.get();
    }
    result.get(10, SECONDS);
    // segments are emitted when the worker scope closes, which can trail the future's completion
    sink.awaitSegmentsQuiet();
    root.finish();
  }

  private static Supplier<String> await(CountDownLatch release) {
    return () -> {
      try {
        release.await(10, SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return "v";
    };
  }

  private static List<Long> edge(int from, int to, byte kind) {
    List<Long> edge = new ArrayList<>();
    edge.add((long) from);
    edge.add((long) to);
    edge.add((long) kind);
    return edge;
  }

  @SafeVarargs
  private static <T> List<T> listOf(T... values) {
    List<T> list = new ArrayList<>();
    for (T value : values) {
      list.add(value);
    }
    return list;
  }

  private static Set<Integer> setOf(Integer... values) {
    Set<Integer> set = new HashSet<>();
    for (Integer value : values) {
      set.add(value);
    }
    return set;
  }

  static final class RecordingSink implements LogicalTaskSink {
    private final AtomicLong ticks = new AtomicLong();
    final List<long[]> edges = new ArrayList<>();
    final List<Integer> segments = new ArrayList<>();
    // per segment: readyTicks, startTicks, endTicks, taskId, flags
    final List<long[]> segmentTicks = new ArrayList<>();
    final List<String> segmentPools = new ArrayList<>();
    final Set<String> taskTypes = new HashSet<>();
    final Set<String> poolIds = new HashSet<>();
    private volatile long lastSegmentNanos;

    @Override
    public long currentTicks() {
      return ticks.incrementAndGet();
    }

    @Override
    public void setCurrentTaskId(int taskId) {}

    @Override
    public synchronized void recordLogicalTask(
        long localRootSpanId,
        long spanId,
        int taskId,
        String taskType,
        String poolId,
        long readyTicks,
        long startTicks,
        long endTicks,
        byte flags) {
      if (taskId != 1) {
        segments.add(taskId);
        segmentTicks.add(new long[] {readyTicks, startTicks, endTicks, taskId, flags});
        segmentPools.add(poolId);
        taskTypes.add(taskType);
        poolIds.add(poolId);
      }
      lastSegmentNanos = System.nanoTime();
    }

    @Override
    public synchronized void recordLogicalEdge(
        long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
      edges.add(new long[] {fromTaskId, toTaskId, kind});
    }

    synchronized List<List<Long>> edgesOfKind(byte kind) {
      List<List<Long>> matching = new ArrayList<>();
      for (long[] edge : edges) {
        if (edge[2] == kind) {
          matching.add(edge((int) edge[0], (int) edge[1], kind));
        }
      }
      return matching;
    }

    synchronized List<long[]> segmentsOf(int taskId) {
      List<long[]> matching = new ArrayList<>();
      for (long[] segment : segmentTicks) {
        if (segment[3] == taskId) {
          matching.add(segment);
        }
      }
      return matching;
    }

    synchronized String poolOf(int taskId) {
      for (int i = 0; i < segmentTicks.size(); i++) {
        if (segmentTicks.get(i)[3] == taskId) {
          return segmentPools.get(i);
        }
      }
      return null;
    }

    synchronized Set<Integer> segmentTaskIds() {
      return new HashSet<>(segments);
    }

    void awaitSegmentsQuiet() throws InterruptedException {
      Thread.sleep(100);
      long deadline = System.nanoTime() + SECONDS.toNanos(5);
      while (System.nanoTime() < deadline
          && System.nanoTime() - lastSegmentNanos < SECONDS.toNanos(1) / 5) {
        Thread.sleep(20);
      }
    }
  }
}
