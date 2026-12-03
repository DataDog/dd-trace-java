package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.JOIN_AND;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.JOIN_OR;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import completablefuture.CompletableFutureLogicalTaskForkedTest.RecordingSink;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Every {@code CompletableFuture} dependent that a completing task runs inline gets its input edge
 * from that task. Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class LogicalTaskInlineStageEdgeForkedTest extends AbstractInstrumentationTest {
  private final RecordingSink sink = new RecordingSink();
  // typed Object: test class signatures must not name bootstrap classes
  private Object engine;
  private ExecutorService executor;

  @BeforeEach
  void installEngine() {
    assertTrue(LogicalTasks.CONFIGURED);
    LogicalTasks installed = new LogicalTasks(sink, 1.0, 2000, SECONDS.toNanos(60));
    LogicalTasks.install(installed);
    engine = installed;
    executor = Executors.newFixedThreadPool(2, r -> new Thread(r, "inline-edge-pool"));
  }

  @AfterEach
  void uninstallEngine() {
    LogicalTasks.uninstall((LogicalTasks) engine);
    executor.shutdownNow();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "thenApply",
        "thenAccept",
        "thenRun",
        "handle",
        "whenComplete",
        "exceptionally",
        "thenCompose",
        "exceptionallyCompose"
      })
  void callbackStageOnAPromiseGetsTheCompleteEdgeFromItsCompleter(String combinator)
      throws Exception {
    Method exceptionallyCompose = jdkMethod("exceptionallyCompose", Function.class);
    assumeTrue(
        !"exceptionallyCompose".equals(combinator) || exceptionallyCompose != null,
        "exceptionallyCompose needs JDK 12+");

    underRoot(() -> {
      CompletableFuture<String> promise = new CompletableFuture<>();
      CompletableFuture<?> stage = uniStage(promise, combinator, exceptionallyCompose);
      completeLater(promise);
      return stage;
    });

    // tasks: 2 the stage, 3 the runnable that completes the promise and runs the stage inline
    assertEquals(Arrays.asList(edge(1, 2, FORK), edge(1, 3, FORK)), sink.edgesOfKind(FORK));
    assertEquals(Arrays.asList(edge(3, 2, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  @ParameterizedTest
  @ValueSource(strings = {"thenCombine", "thenAcceptBoth", "runAfterBoth"})
  void bothStageOnAPromiseJoinsItsCompleterAndItsDoneInput(String combinator) throws Exception {
    underRoot(() -> {
      CompletableFuture<String> promise = new CompletableFuture<>();
      CompletableFuture<String> done = CompletableFuture.completedFuture("d");
      CompletableFuture<?> stage;
      switch (combinator) {
        case "thenCombine":
          stage = promise.thenCombine(done, String::concat);
          break;
        case "thenAcceptBoth":
          stage = promise.thenAcceptBoth(done, (left, right) -> {});
          break;
        default:
          stage = promise.runAfterBoth(done, () -> {});
      }
      completeLater(promise);
      return stage;
    });

    assertEquals(Arrays.asList(edge(1, 2, FORK), edge(1, 3, FORK)), sink.edgesOfKind(FORK));
    // the done input's edge is emitted at the call, the promise's when it completes
    assertEquals(
        Arrays.asList(edge(0, 2, JOIN_AND), edge(3, 2, JOIN_AND)), sink.edgesOfKind(JOIN_AND));
  }

  @ParameterizedTest
  @ValueSource(strings = {"applyToEither", "acceptEither", "runAfterEither"})
  void eitherStageOnAPromiseGetsTheOrEdgeFromItsCompleter(String combinator) throws Exception {
    underRoot(() -> {
      CompletableFuture<String> promise = new CompletableFuture<>();
      CompletableFuture<String> never = new CompletableFuture<>();
      CompletableFuture<?> stage;
      switch (combinator) {
        case "applyToEither":
          stage = promise.applyToEither(never, String::length);
          break;
        case "acceptEither":
          stage = promise.acceptEither(never, value -> {});
          break;
        default:
          stage = promise.runAfterEither(never, () -> {});
      }
      completeLater(promise);
      return stage;
    });

    assertEquals(Arrays.asList(edge(1, 2, FORK), edge(1, 3, FORK)), sink.edgesOfKind(FORK));
    assertEquals(Arrays.asList(edge(3, 2, JOIN_OR)), sink.edgesOfKind(JOIN_OR));
  }

  @ParameterizedTest
  @ValueSource(strings = {"copy", "minimalCompletionStage", "minimalToCompletableFuture"})
  void stageOnACopyOfAPromiseGetsTheCompleteEdgeFromTheCompleter(String relay) throws Exception {
    Method method = relayMethod(relay);

    underRoot(() -> {
      CompletableFuture<String> promise = new CompletableFuture<>();
      CompletableFuture<?> stage =
          relayOf(method, relay, promise).thenApply(String::length).toCompletableFuture();
      completeLater(promise);
      return stage;
    });

    assertEquals(Arrays.asList(edge(1, 2, FORK), edge(1, 3, FORK)), sink.edgesOfKind(FORK));
    assertEquals(Arrays.asList(edge(3, 2, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  @ParameterizedTest
  @ValueSource(strings = {"copy", "minimalCompletionStage", "minimalToCompletableFuture"})
  void stageOnACopyOfACompletedFutureGetsTheCompleteEdgeFromItsProducer(String relay)
      throws Exception {
    Method method = relayMethod(relay);

    underRoot(() -> {
      CompletableFuture<String> supplied = CompletableFuture.supplyAsync(() -> "v", executor);
      long deadline = System.nanoTime() + SECONDS.toNanos(10);
      while (!supplied.isDone() && System.nanoTime() < deadline) {
        Thread.yield();
      }
      assertTrue(supplied.isDone(), "the producer finished before the copy");
      return relayOf(method, relay, supplied)
          .thenApplyAsync(String::length, executor)
          .toCompletableFuture();
    });

    // tasks: 2 the supplier, 3 the stage
    assertEquals(Arrays.asList(edge(1, 2, FORK), edge(1, 3, FORK)), sink.edgesOfKind(FORK));
    assertEquals(Arrays.asList(edge(2, 3, COMPLETE)), sink.edgesOfKind(COMPLETE));
  }

  private void completeLater(CompletableFuture<String> promise) {
    CompletableFuture.runAsync(() -> promise.complete("v"), executor);
  }

  private static CompletableFuture<?> uniStage(
      CompletableFuture<String> promise, String combinator, Method exceptionallyCompose) {
    switch (combinator) {
      case "thenApply":
        return promise.thenApply(String::length);
      case "thenAccept":
        return promise.thenAccept(value -> {});
      case "thenRun":
        return promise.thenRun(() -> {});
      case "handle":
        return promise.handle((value, error) -> value);
      case "whenComplete":
        return promise.whenComplete((value, error) -> {});
      case "exceptionally":
        return promise.exceptionally(error -> "fallback");
      case "thenCompose":
        return promise.thenCompose(CompletableFuture::completedFuture);
      case "exceptionallyCompose":
        Function<Throwable, CompletionStage<String>> resume =
            error -> CompletableFuture.completedFuture("fallback");
        return invoke(exceptionallyCompose, promise, resume);
      default:
        throw new IllegalArgumentException(combinator);
    }
  }

  /** The JDK 9+ method that makes {@code relay}, or fails the assumption on a JDK 8. */
  private static Method relayMethod(String relay) {
    String name = "copy".equals(relay) ? "copy" : "minimalCompletionStage";
    Method method = jdkMethod(name);
    assumeTrue(method != null, name + " needs JDK 9+");
    return method;
  }

  private static CompletionStage<String> relayOf(
      Method method, String relay, CompletableFuture<String> source) {
    CompletionStage<String> relayed = invoke(method, source);
    return "minimalToCompletableFuture".equals(relay) ? relayed.toCompletableFuture() : relayed;
  }

  private static Method jdkMethod(String name, Class<?>... parameterTypes) {
    try {
      return CompletableFuture.class.getMethod(name, parameterTypes);
    } catch (NoSuchMethodException e) {
      return null;
    }
  }

  @SuppressWarnings("unchecked")
  private static <T> T invoke(Method method, CompletableFuture<?> source, Object... args) {
    try {
      return (T) method.invoke(source, args);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(method.getName(), e);
    }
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

  private static List<Long> edge(int from, int to, byte kind) {
    return Arrays.asList((long) from, (long) to, (long) kind);
  }
}
