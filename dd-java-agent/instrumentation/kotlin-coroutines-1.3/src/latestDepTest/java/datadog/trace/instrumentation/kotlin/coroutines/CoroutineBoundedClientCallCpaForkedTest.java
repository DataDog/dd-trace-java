package datadog.trace.instrumentation.kotlin.coroutines;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.Collections.emptyList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * A coroutine that issued a bounded client call and suspends on something else, then resumes on the
 * thread that issued the call, did not wait for the call: the call gives the coroutine no edge.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class CoroutineBoundedClientCallCpaForkedTest extends AbstractCoroutineCpaTest {
  private static final String TYPE = LogicalTasks.boundedCallType("test-client", "db");

  @Test
  void coroutineSuspendingOnAnUnrelatedDelayAfterACallGetsNoEdgeFromTheCall() throws Exception {
    ExecutorService confined =
        Executors.newSingleThreadExecutor(r -> new Thread(r, "cpa-confined"));
    AtomicInteger coroutine = new AtomicInteger(-1);
    AtomicReference<AgentSpan> issued = new AtomicReference<>();
    try {
      underRoot(() ->
          CpaCoroutineScenarios.launchCallThenDelay(
              confined,
              () -> {
                recordTaskInto(coroutine).run();
                // an asynchronous client: the call is issued, the coroutine goes on
                AgentSpan client = startSpan("test", "client.op");
                LogicalTasks.forkClientCall(client, TYPE);
                issued.set(client);
              },
              () -> issued.get().finish()));
    } finally {
      confined.shutdownNow();
    }

    assertTrue(coroutine.get() > ROOT, "the coroutine is a task of its own: " + coroutine);
    assertTrue(
        PROFILING.ranTask(coroutine.get() + 1, TYPE),
        "the call was forked and recorded: " + PROFILING.tasks());
    List<List<Long>> intoCoroutine = new ArrayList<>();
    for (List<Long> e : PROFILING.edgesOfKind(COMPLETE)) {
      if (e.get(1) == coroutine.get()) {
        intoCoroutine.add(e);
      }
    }
    assertEquals(emptyList(), intoCoroutine, "edges: " + PROFILING.edges());
  }
}
