package datadog.trace.instrumentation.pekko.concurrent;

import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.SORT_BY_START_TIME;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.pekko.dispatch.ForkJoinExecutorConfigurator.PekkoForkJoinPool;
import org.apache.pekko.dispatch.ForkJoinExecutorConfigurator.PekkoForkJoinTask;
import org.junit.jupiter.api.Test;

class PekkoForkJoinTaskForkedTest extends AbstractInstrumentationTest {
  @Test
  void publishesTraceAfterRunnableFinishes() throws InterruptedException {
    ForkJoinPool pool = newPool();
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = activateSpan(parent)) {
      pool.execute(() -> startSpan("test", "child").finish());
    } finally {
      parent.finish();
      pool.shutdown();
    }
    assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

    assertTraces(
        trace(
            SORT_BY_START_TIME,
            span().root().operationName("parent"),
            span().childOfPrevious().operationName("child")));
  }

  @Test
  void publishesTraceAfterRejectedSubmission() {
    ForkJoinPool pool = newPool();
    pool.shutdown();

    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = activateSpan(parent)) {
      assertThrows(
          RejectedExecutionException.class,
          () -> pool.execute(() -> startSpan("test", "unexpected child").finish()));
    } finally {
      parent.finish();
    }

    assertTraces(trace(span().root().operationName("parent")));
  }

  @Test
  void publishesTraceWhenQueuedTaskIsCancelled() throws InterruptedException {
    ForkJoinPool pool = newPool();
    CountDownLatch releaseWorker = new CountDownLatch(1);
    try {
      pool.execute(() -> {
        try {
          releaseWorker.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      PekkoForkJoinTask task =
          new PekkoForkJoinTask(() -> startSpan("test", "unexpected child").finish());
      AgentSpan parent = startSpan("test", "parent");
      try (ContextScope ignored = activateSpan(parent)) {
        pool.execute(task);
      } finally {
        parent.finish();
      }

      assertTrue(task.cancel(false));
      assertTraces(trace(span().root().operationName("parent")));
    } finally {
      releaseWorker.countDown();
      pool.shutdown();
      assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  private static ForkJoinPool newPool() {
    return new PekkoForkJoinPool(1, ForkJoinPool.defaultForkJoinWorkerThreadFactory, null);
  }
}

@WithConfig(key = "trace.fjp.enabled", value = "false")
class PekkoForkJoinFallbackForkedTest extends PekkoForkJoinTaskForkedTest {}
