package datadog.trace.instrumentation.kotlin.coroutines;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.CoroutineName;
import kotlinx.coroutines.Dispatchers;
import org.junit.jupiter.api.Test;

/** A coroutine launched by a CPA task is a task of its own, forked from the launching task. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class CoroutineForkCpaForkedTest extends AbstractCoroutineCpaTest {
  @Test
  void asyncOnAnotherDispatcherRunsAsATaskForkedFromTheLauncher() throws Exception {
    AtomicInteger task = new AtomicInteger(-1);
    underRoot(
        () -> CpaCoroutineScenarios.asyncAwait(Dispatchers.getDefault(), recordTaskInto(task)));

    assertTrue(task.get() > ROOT, "not collapsed into the root: task " + task);
    assertEquals(
        singletonList(edge(ROOT, task.get(), FORK)),
        PROFILING.edgesOfKind(FORK),
        "tasks: " + PROFILING.tasks());
    assertTrue(
        PROFILING.ranTask(task.get(), "kotlinx.coroutines.DeferredCoroutine"),
        "segments of the coroutine are its own");
  }

  @Test
  void runBlockingBodyRunsInTheCallersTask() throws Exception {
    AtomicInteger task = new AtomicInteger(-1);
    underRoot(() -> CpaCoroutineScenarios.runBlockingBody(recordTaskInto(task)));

    assertEquals(ROOT, task.get());
    assertEquals(0, PROFILING.edgesOfKind(FORK).size(), "edges: " + PROFILING.edges());
  }

  @Test
  void everyResumptionOfALaunchedCoroutineRunsAsItsTask() throws Exception {
    AtomicInteger before = new AtomicInteger(-1);
    AtomicInteger after = new AtomicInteger(-1);
    underRoot(() ->
        CpaCoroutineScenarios.launchSuspendResume(
            Dispatchers.getDefault(), recordTaskInto(before), recordTaskInto(after)));

    assertTrue(before.get() > ROOT, "task " + before);
    assertEquals(before.get(), after.get(), "the resumption after delay runs as the same task");
    assertEquals(1, PROFILING.edgesOfKind(FORK).size(), "edges: " + PROFILING.edges());
  }

  @Test
  void laterSegmentsOfASuspendedCoroutineDoNotKeepTheForkReadiness() throws Exception {
    AtomicInteger before = new AtomicInteger(-1);
    underRoot(() ->
        CpaCoroutineScenarios.launchSuspendResume(
            Dispatchers.getDefault(), recordTaskInto(before), () -> {}));

    List<long[]> segments = PROFILING.segmentsOf(before.get());
    assertTrue(segments.size() >= 2, "one segment per run: " + segments.size());
    long[] first = segments.get(0);
    long[] second = segments.get(1);
    assertTrue(first[2] > 0, "the first run was queued from the launch");
    assertTrue(
        second[2] == 0 || second[2] >= first[1],
        "ready no earlier than the end of the run before it, or unknown: " + second[2]);
  }

  @Test
  void unconfinedLaunchRunsAsATaskOfItsOwn() throws Exception {
    AtomicInteger task = new AtomicInteger(-1);
    underRoot(
        () -> CpaCoroutineScenarios.launchJoin(Dispatchers.getUnconfined(), recordTaskInto(task)));

    assertTrue(task.get() > ROOT, "task " + task);
    assertEquals(singletonList(edge(ROOT, task.get(), FORK)), PROFILING.edgesOfKind(FORK));
  }

  @Test
  void nestedAsyncForksFromTheParentCoroutineNotTheRoot() throws Exception {
    AtomicInteger outer = new AtomicInteger(-1);
    AtomicInteger inner = new AtomicInteger(-1);
    underRoot(() ->
        CpaCoroutineScenarios.nestedAsync(
            Dispatchers.getDefault(), recordTaskInto(outer), recordTaskInto(inner)));

    assertTrue(outer.get() > ROOT && inner.get() > ROOT, outer + " " + inner);
    assertNotEquals(outer.get(), inner.get());
    assertTrue(PROFILING.edgesOfKind(FORK).contains(edge(ROOT, outer.get(), FORK)));
    assertTrue(
        PROFILING.edgesOfKind(FORK).contains(edge(outer.get(), inner.get(), FORK)),
        "edges: " + PROFILING.edges());
  }

  @Test
  void withContextOnAnotherDispatcherRunsAsATask() throws Exception {
    AtomicInteger task = new AtomicInteger(-1);
    underRoot(
        () -> CpaCoroutineScenarios.withContextBody(Dispatchers.getIO(), recordTaskInto(task)));

    assertTrue(task.get() > ROOT, "task " + task);
    assertEquals(singletonList(edge(ROOT, task.get(), FORK)), PROFILING.edgesOfKind(FORK));
  }

  @Test
  void withContextKeepingTheDispatcherRunsInTheCallersTask() throws Exception {
    AtomicInteger task = new AtomicInteger(-1);
    underRoot(() ->
        CpaCoroutineScenarios.withContextBody(new CoroutineName("same"), recordTaskInto(task)));
    AtomicInteger empty = new AtomicInteger(-1);
    underRoot(() ->
        CpaCoroutineScenarios.withContextBody(
            EmptyCoroutineContext.INSTANCE, recordTaskInto(empty)));

    assertEquals(ROOT, task.get());
    assertEquals(ROOT, empty.get());
    assertEquals(0, PROFILING.edgesOfKind(FORK).size(), "edges: " + PROFILING.edges());
  }

  @Test
  void coroutineScopeRunsInTheCallersTask() throws Exception {
    AtomicInteger task = new AtomicInteger(-1);
    underRoot(() -> CpaCoroutineScenarios.coroutineScopeBody(recordTaskInto(task)));

    assertEquals(ROOT, task.get());
    assertEquals(0, PROFILING.edgesOfKind(FORK).size(), "edges: " + PROFILING.edges());
  }
}
