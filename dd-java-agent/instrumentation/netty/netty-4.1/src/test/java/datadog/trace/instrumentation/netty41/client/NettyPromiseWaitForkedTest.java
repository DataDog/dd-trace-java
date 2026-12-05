package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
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
 * A task blocked in {@code await} or {@code sync} of a pending promise, and a listener added to
 * one, link to the task that completes the promise, or to 0 when the completer is outside the
 * trace.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = "integration.netty-promise.enabled", value = "true")
class NettyPromiseWaitForkedTest extends NettyLogicalTaskSupport {
  static final int OUTSIDE = 0;
  static final long WAIT_MILLIS = 120;

  private final AtomicInteger completerTask = new AtomicInteger(-1);
  private final AtomicInteger listenerTask = new AtomicInteger(-1);

  private Promise<String> newPromise() {
    return new DefaultPromise<>(loop.next());
  }

  /** Completes {@code promise} from a plain thread that no instrumentation traces. */
  private static Thread completeFromOutside(Promise<String> promise) {
    Thread thread =
        new Thread(
            () -> {
              sleep(WAIT_MILLIS);
              promise.setSuccess("done");
            },
            "untraced-completer");
    thread.start();
    return thread;
  }

  /** Completes {@code promise} on the event loop, in a task forked from the calling task. */
  private void completeFromATask(Promise<String> promise) {
    loop.next()
        .execute(() -> {
          completerTask.set(currentTaskId());
          sleep(WAIT_MILLIS);
          promise.setSuccess("done");
        });
  }

  @Test
  void awaitOfAPromiseCompletedOutsideTheTraceLinksFromZero() throws Exception {
    Promise<String> promise = newPromise();

    long trace =
        underRoot(() -> {
          Thread untraced = completeFromOutside(promise);
          promise.awaitUninterruptibly();
          untraced.join();
          return CompletableFuture.completedFuture(null);
        });

    assertTrue(
        sink.edges(trace).contains(edge(OUTSIDE, ROOT, COMPLETE)),
        "the wait ends at a completion from outside: " + sink.describe(trace));
  }

  @Test
  void syncOfAPromiseCompletedByATracedTaskLinksThatTask() throws Exception {
    Promise<String> promise = newPromise();

    long trace =
        underRoot(() -> {
          completeFromATask(promise);
          promise.sync();
          return CompletableFuture.completedFuture(null);
        });

    assertNotEquals(-1, completerTask.get(), "the completer ran as a task");
    assertTrue(
        sink.edges(trace).contains(edge(completerTask.get(), ROOT, COMPLETE)),
        "the wait ends at the task that completed it: " + sink.describe(trace));
    assertFalse(
        sink.edges(trace).contains(edge(OUTSIDE, ROOT, COMPLETE)),
        "no edge from outside: " + sink.describe(trace));
  }

  @Test
  void awaitThatTimesOutLeavesNoEdgeForALaterCompletion() throws Exception {
    Promise<String> promise = newPromise();

    long trace =
        underRoot(() -> {
          assertFalse(promise.awaitUninterruptibly(30, MILLISECONDS));
          completeFromOutside(promise).join();
          return CompletableFuture.completedFuture(null);
        });

    for (List<Long> e : sink.edges(trace)) {
      assertFalse(
          e.get(1) == ROOT && e.get(2) == COMPLETE, "no wake edge: " + sink.describe(trace));
    }
  }

  @Test
  void listenerOfAPendingPromiseCompletedOutsideTheTraceLinksFromZero() throws Exception {
    Promise<String> promise = newPromise();

    long trace =
        underRoot(() -> {
          CompletableFuture<Void> ran = new CompletableFuture<>();
          promise.addListener(future -> {
            listenerTask.set(currentTaskId());
            ran.complete(null);
          });
          completeFromOutside(promise);
          return ran;
        });

    assertNotEquals(-1, listenerTask.get(), "the listener ran");
    assertEquals(
        true,
        sink.edges(trace).contains(edge(OUTSIDE, listenerTask.get(), COMPLETE)),
        "completed from outside: " + sink.describe(trace));
  }

  @Test
  void awaitOfADonePromiseRecordsNothingToWaitFor() throws Exception {
    Promise<String> promise = newPromise();
    promise.setSuccess("done");

    long trace =
        underRoot(() -> {
          promise.awaitUninterruptibly();
          return CompletableFuture.completedFuture(null);
        });

    assertTrue(sink.allEdges().isEmpty(), "no edges: " + sink.describe(trace));
  }

  @Test
  void awaitOfAnUnsampledRootRecordsNothing() throws Exception {
    LogicalTasks unsampled = new LogicalTasks(sink, 0.0, 5000, SECONDS.toNanos(60));
    LogicalTasks.install(unsampled);
    engine = unsampled;
    Promise<String> promise = newPromise();

    underRoot(() -> {
      Thread untraced = completeFromOutside(promise);
      promise.awaitUninterruptibly();
      untraced.join();
      return CompletableFuture.completedFuture(null);
    });

    assertTrue(sink.typesSeen().isEmpty(), "segments: " + sink.typesSeen());
    assertTrue(sink.allEdges().isEmpty(), "edges: " + sink.allEdges());
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
