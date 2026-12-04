package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Characterization: work submitted to a Netty event loop is a task forked from its submitter. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class NettyEventLoopTaskForkedTest extends NettyLogicalTaskSupport {

  @Test
  void executeForksATaskThatRunsOnTheEventLoop() throws Exception {
    long trace =
        underRoot(() -> {
          CompletableFuture<Long> done = new CompletableFuture<>();
          loop.next().execute(() -> done.complete(1L));
          return done;
        });

    assertForkedLoopTask(trace);
  }

  @Test
  void scheduleForksATaskThatRunsOnTheEventLoop() throws Exception {
    long trace =
        underRoot(() -> {
          CompletableFuture<Long> done = new CompletableFuture<>();
          loop.next().schedule(() -> done.complete(1L), 10, TimeUnit.MILLISECONDS);
          return done;
        });

    assertForkedLoopTask(trace);
  }

  private void assertForkedLoopTask(long trace) {
    Integer task = null;
    for (Seg s : sink.segments(trace)) {
      if (s.thread.startsWith(LOOP) && s.taskId != ROOT) {
        task = s.taskId;
      }
    }
    assertNotNull(task, "a task ran on the event loop: " + sink.describe(trace));
    assertTrue(
        sink.edges(trace).contains(edge(ROOT, task, FORK)),
        "forked by the submitter: " + sink.edges(trace));
    for (Seg s : sink.segmentsOf(trace, ROOT)) {
      assertFalse(s.thread.startsWith(LOOP), "a root segment on the event loop: " + s);
    }
  }
}
