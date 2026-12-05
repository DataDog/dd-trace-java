package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.Promise;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * A Netty promise listener is a CPA task of its own. One added to a promise that is not done awaits
 * the task that completes it: its readiness is unknown and a COMPLETE edge links the completer to
 * it.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = "integration.netty-promise.enabled", value = "true")
class NettyPromiseListenerForkedTest extends NettyLogicalTaskSupport {
  private final AtomicInteger listenerTask = new AtomicInteger(-1);
  private final AtomicInteger completerTask = new AtomicInteger(-1);

  private Promise<String> newPromise() {
    return new DefaultPromise<>(loop.next());
  }

  /** Adds a listener that records its task id to {@code promise} and returns when it ran. */
  private CompletableFuture<Void> listen(Promise<String> promise) {
    CompletableFuture<Void> ran = new CompletableFuture<>();
    promise.addListener(future -> {
      listenerTask.set(currentTaskId());
      ran.complete(null);
    });
    return ran;
  }

  /** Completes {@code promise} on the event loop, in a task forked from the calling task. */
  private void completeOnTheLoop(Promise<String> promise) {
    loop.next()
        .execute(() -> {
          completerTask.set(currentTaskId());
          promise.setSuccess("done");
        });
  }

  @Test
  void aListenerOfAPendingPromiseStartsAfterTheTaskThatCompletesTheOne() throws Exception {
    Promise<String> promise = newPromise();

    long trace =
        underRoot(() -> {
          CompletableFuture<Void> ran = listen(promise);
          completeOnTheLoop(promise);
          return ran;
        });

    assertNotEquals(-1, listenerTask.get(), "the listener ran");
    assertNotEquals(-1, completerTask.get(), "the completer ran");
    assertNotEquals(ROOT, listenerTask.get(), "the listener is a task of its own");
    assertTrue(
        sink.edges(trace).contains(edge(completerTask.get(), listenerTask.get(), COMPLETE)),
        "the completer links to the listener: " + sink.describe(trace));
    assertTrue(
        sink.edges(trace).contains(edge(ROOT, listenerTask.get(), FORK)),
        "the listener is forked where it is added: " + sink.describe(trace));
    List<Seg> segments = sink.segmentsOf(trace, listenerTask.get());
    assertFalse(segments.isEmpty(), "the listener recorded a segment");
    assertFalse(segments.get(0).readyKnown, "readiness is the completer's end: " + segments);
  }

  @Test
  void aListenerOfADonePromiseKeepsItsRegistrationReadinessAndGetsNoCompleteEdge()
      throws Exception {
    Promise<String> promise = newPromise();
    promise.setSuccess("done");

    long trace = underRoot(() -> listen(promise));

    assertNotEquals(-1, listenerTask.get(), "the listener ran");
    for (List<Long> e : sink.edges(trace)) {
      assertFalse(
          e.get(1) == listenerTask.get() && e.get(2) == COMPLETE,
          "a done promise has no completer: " + sink.describe(trace));
    }
    List<Seg> segments = sink.segmentsOf(trace, listenerTask.get());
    assertEquals(1, segments.size(), "one run: " + segments);
    assertTrue(segments.get(0).readyKnown, "ready at the registration: " + segments);
  }

  @Test
  void aListenerOfAnUnsampledRootRecordsNothing() throws Exception {
    LogicalTasks unsampled = new LogicalTasks(sink, 0.0, 5000, SECONDS.toNanos(60));
    LogicalTasks.install(unsampled);
    engine = unsampled;
    Promise<String> promise = newPromise();

    underRoot(() -> {
      CompletableFuture<Void> ran = listen(promise);
      completeOnTheLoop(promise);
      return ran;
    });

    assertTrue(sink.typesSeen().isEmpty(), "segments: " + sink.typesSeen());
    assertTrue(sink.allEdges().isEmpty(), "edges: " + sink.allEdges());
  }
}
