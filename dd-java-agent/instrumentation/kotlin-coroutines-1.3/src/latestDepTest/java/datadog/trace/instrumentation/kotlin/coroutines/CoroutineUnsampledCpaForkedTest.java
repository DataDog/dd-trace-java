package datadog.trace.instrumentation.kotlin.coroutines;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.concurrent.atomic.AtomicInteger;
import kotlinx.coroutines.Dispatchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Coroutines of an unsampled trace record nothing and never look their task up. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "0")
class CoroutineUnsampledCpaForkedTest extends AbstractCoroutineCpaTest {
  private final AtomicInteger lookups = new AtomicInteger();

  @AfterEach
  void stopCounting() {
    LogicalTasks.countCurrentTaskLookups(null);
  }

  @Test
  void unsampledCoroutinesGetNoTaskNoEdgeAndNoLookup() throws Exception {
    AtomicInteger task = new AtomicInteger(-1);
    LogicalTasks.countCurrentTaskLookups(lookups);
    underRoot(() -> {
      CpaCoroutineScenarios.asyncAwait(Dispatchers.getDefault(), recordTaskInto(task));
      CpaCoroutineScenarios.awaitDeferredCompletedBy(executor, () -> {});
      CpaCoroutineScenarios.withContextBody(Dispatchers.getIO(), () -> {});
    });
    int lookupsOfHooks = lookups.get() - 1; // the recording body looks its own task up once

    assertEquals(0, task.get(), "no task");
    assertEquals(0, PROFILING.edges().size(), "edges: " + PROFILING.edges());
    assertEquals(0, lookupsOfHooks, "the hooks skip unsampled traffic without a lookup");
  }
}
