package datadog.trace.instrumentation.kotlin.coroutines;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.concurrent.atomic.AtomicInteger;
import kotlinx.coroutines.Dispatchers;
import org.junit.jupiter.api.Test;

/**
 * A caller suspended in {@code withContext} or {@code coroutineScope} resumes when the scope's
 * coroutine completes, not through a cancellable continuation: the task that completed it gets the
 * edge.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class CoroutineScopeJoinCpaForkedTest extends AbstractCoroutineCpaTest {
  @Test
  void withContextOnAnotherDispatcherLinksItsTaskToTheCaller() throws Exception {
    AtomicInteger task = new AtomicInteger(-1);
    Runnable record = recordTaskInto(task);
    Thread root = Thread.currentThread();
    underRoot(() ->
        CpaCoroutineScenarios.withContextBody(
            Dispatchers.getIO(),
            () -> {
              record.run();
              awaitEventLoopParked(root);
            }));

    assertTrue(task.get() > ROOT, "task " + task);
    assertEquals(
        singletonList(edge(task.get(), ROOT, COMPLETE)),
        PROFILING.edgesOfKind(COMPLETE),
        "edges: " + PROFILING.edges());
  }

  @Test
  void coroutineScopeLinksTheLastChildToTheCaller() throws Exception {
    AtomicInteger child = new AtomicInteger(-1);
    Runnable record = recordTaskInto(child);
    Thread root = Thread.currentThread();
    underRoot(() ->
        CpaCoroutineScenarios.scopeWithChild(
            Dispatchers.getDefault(),
            () -> {
              record.run();
              awaitEventLoopParked(root);
            }));

    assertTrue(child.get() > ROOT, "task " + child);
    assertEquals(
        singletonList(edge(child.get(), ROOT, COMPLETE)),
        PROFILING.edgesOfKind(COMPLETE),
        "edges: " + PROFILING.edges());
  }

  @Test
  void scopeThatNeverSuspendsTheCallerAddsNoEdge() throws Exception {
    underRoot(() -> CpaCoroutineScenarios.coroutineScopeBody(() -> {}));

    assertEquals(0, PROFILING.edgesOfKind(COMPLETE).size(), "edges: " + PROFILING.edges());
  }
}
