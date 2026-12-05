package datadog.trace.instrumentation.kotlin.coroutines;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import kotlinx.coroutines.Dispatchers;
import org.junit.jupiter.api.Test;

/**
 * A coroutine resumed by another task gets an edge from it, so the wait it ended is linked to the
 * task that ended it.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class CoroutineResumeCpaForkedTest extends AbstractCoroutineCpaTest {
  @Test
  void deferredCompletedByATaskLinksItToTheAwaitingBody() throws Exception {
    AtomicInteger completer = new AtomicInteger(-1);
    Runnable record = recordTaskInto(completer);
    Thread root = Thread.currentThread();
    underRoot(() ->
        CpaCoroutineScenarios.awaitDeferredCompletedBy(
            executor,
            () -> {
              awaitEventLoopParked(root);
              sleep(50);
              record.run();
            }));

    assertTrue(completer.get() > ROOT, "the completer is a task of its own: " + completer);
    assertEquals(
        singletonList(edge(completer.get(), ROOT, COMPLETE)),
        PROFILING.edgesOfKind(COMPLETE),
        "edges: " + PROFILING.edges());
  }

  @Test
  void launchedCoroutineIsLinkedFromTheTaskThatCompletesWhatItAwaits() throws Exception {
    AtomicInteger completer = new AtomicInteger(-1);
    AtomicInteger resumed = new AtomicInteger(-1);
    Runnable recordCompleter = recordTaskInto(completer);
    Runnable recordResumed = recordTaskInto(resumed);
    Thread root = Thread.currentThread();
    underRoot(() ->
        CpaCoroutineScenarios.launchedAwaitDeferredCompletedBy(
            Dispatchers.getDefault(),
            executor,
            () -> {
              awaitEventLoopParked(root);
              sleep(50);
              recordCompleter.run();
            },
            () -> {
              recordResumed.run();
              sleep(20);
            }));

    assertTrue(completer.get() > ROOT && resumed.get() > ROOT, completer + " " + resumed);
    assertNotEquals(completer.get(), resumed.get());
    assertTrue(
        PROFILING.edgesOfKind(COMPLETE).contains(edge(completer.get(), resumed.get(), COMPLETE)),
        "completer to the coroutine it resumed: " + PROFILING.edges());
    assertTrue(
        PROFILING.edgesOfKind(COMPLETE).contains(edge(resumed.get(), ROOT, COMPLETE)),
        "the coroutine to the root that joins it: " + PROFILING.edges());
  }

  @Test
  void unconfinedResumeRunsAsTheCoroutineAndIsLinkedFromTheCompleter() throws Exception {
    AtomicInteger completer = new AtomicInteger(-1);
    AtomicInteger resumed = new AtomicInteger(-1);
    Runnable recordCompleter = recordTaskInto(completer);
    Runnable recordResumed = recordTaskInto(resumed);
    Thread root = Thread.currentThread();
    underRoot(() ->
        CpaCoroutineScenarios.launchedAwaitDeferredCompletedBy(
            Dispatchers.getUnconfined(),
            executor,
            () -> {
              awaitEventLoopParked(root);
              sleep(50);
              recordCompleter.run();
            },
            recordResumed));

    assertTrue(completer.get() > ROOT, "completer task " + completer);
    assertTrue(resumed.get() > ROOT, "not owned by the root: " + resumed);
    assertNotEquals(completer.get(), resumed.get(), "the resumed work is the coroutine's");
    assertTrue(
        PROFILING.edgesOfKind(COMPLETE).contains(edge(completer.get(), resumed.get(), COMPLETE)),
        "edges: " + PROFILING.edges());
  }

  @Test
  void awaitingAChildLinksTheChildToTheAwaiter() throws Exception {
    AtomicInteger child = new AtomicInteger(-1);
    Runnable record = recordTaskInto(child);
    Thread root = Thread.currentThread();
    underRoot(() ->
        CpaCoroutineScenarios.awaitChild(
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
  void joiningAChildLinksTheChildToTheJoiner() throws Exception {
    AtomicInteger child = new AtomicInteger(-1);
    Runnable record = recordTaskInto(child);
    Thread root = Thread.currentThread();
    underRoot(() ->
        CpaCoroutineScenarios.launchJoin(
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
  void resumedCoroutineIsQueuedFromItsResumeNotFromItsFork() throws Exception {
    AtomicInteger before = new AtomicInteger(-1);
    underRoot(() ->
        CpaCoroutineScenarios.launchSuspendResume(
            Dispatchers.getDefault(), recordTaskInto(before), () -> {}));

    List<long[]> segments = PROFILING.segmentsOf(before.get());
    assertTrue(segments.size() >= 2, "one segment per run: " + segments.size());
    long[] first = segments.get(0);
    long[] second = segments.get(1);
    assertTrue(second[2] >= first[1], "queued after the first run ended: " + second[2]);
    assertTrue(second[2] <= second[0], "and before the second run started: " + second[2]);
  }

  @Test
  void deferredCompletedOutsideTheTraceAddsNoEdge() throws Exception {
    underRoot(() -> CpaCoroutineScenarios.awaitDeferredCompletedByPlainThread(50));

    assertEquals(0, PROFILING.edgesOfKind(COMPLETE).size(), "edges: " + PROFILING.edges());
  }

  @Test
  void resumeByTheCoroutineItselfAddsNoEdge() throws Exception {
    underRoot(CpaCoroutineScenarios::selfResume);

    assertEquals(0, PROFILING.edgesOfKind(COMPLETE).size(), "edges: " + PROFILING.edges());
  }

  @Test
  void timerResumeOfADelayAddsNoEdgeFromTheParkedRoot() throws Exception {
    AtomicInteger resumed = new AtomicInteger(-1);
    underRoot(() -> CpaCoroutineScenarios.launchDelay(recordTaskInto(resumed)));

    assertNoCompleteEdgeInto(resumed);
  }

  @Test
  void timerResumeInsideAWithTimeoutAddsNoEdgeFromTheParkedRoot() throws Exception {
    AtomicInteger resumed = new AtomicInteger(-1);
    underRoot(() -> CpaCoroutineScenarios.launchDelayInTimeout(recordTaskInto(resumed)));

    assertNoCompleteEdgeInto(resumed);
  }

  @Test
  void completerOfACoroutineOnTheEventLoopStillGetsItsEdge() throws Exception {
    AtomicInteger completer = new AtomicInteger(-1);
    AtomicInteger resumed = new AtomicInteger(-1);
    Runnable recordCompleter = recordTaskInto(completer);
    Runnable recordResumed = recordTaskInto(resumed);
    Thread root = Thread.currentThread();
    underRoot(() ->
        CpaCoroutineScenarios.launchOnLoopAwaitDeferredCompletedBy(
            executor,
            () -> {
              awaitEventLoopParked(root);
              sleep(50);
              recordCompleter.run();
            },
            recordResumed));

    assertTrue(completer.get() > ROOT, "completer task " + completer);
    assertTrue(resumed.get() > ROOT, "the coroutine is a task of its own: " + resumed);
    assertEquals(
        singletonList(edge(completer.get(), resumed.get(), COMPLETE)),
        PROFILING.edgesOfKind(COMPLETE),
        "edges: " + PROFILING.edges());
  }

  @Test
  void timerMarkNestsAndIsPerThread() throws Exception {
    AtomicInteger plainMarked = new AtomicInteger(-1);
    underRoot(() -> {
      assertFalse(DatadogThreadContextElement.resumedByTimer(), "not inside a timer task");
      assertTrue(DatadogThreadContextElement.enterTimerTask(), "the thread runs the sampled root");
      assertTrue(DatadogThreadContextElement.enterTimerTask());
      assertTrue(DatadogThreadContextElement.resumedByTimer());
      DatadogThreadContextElement.exitTimerTask();
      assertTrue(
          DatadogThreadContextElement.resumedByTimer(), "the outer timer task is still running");
      Thread plain =
          new Thread(() ->
              plainMarked.set(
                  DatadogThreadContextElement.enterTimerTask()
                          || DatadogThreadContextElement.resumedByTimer()
                      ? 1
                      : 0));
      plain.start();
      joinQuietly(plain);
      DatadogThreadContextElement.exitTimerTask();
      assertFalse(DatadogThreadContextElement.resumedByTimer(), "all timer tasks ended");
    });

    assertEquals(0, plainMarked.get(), "a thread that runs no sampled task is never marked");
  }

  private static void joinQuietly(Thread thread) {
    try {
      thread.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** The coroutine ran as a task of its own and its resume was not caused by another task. */
  private static void assertNoCompleteEdgeInto(AtomicInteger resumed) {
    assertTrue(resumed.get() > ROOT, "the coroutine is a task of its own: " + resumed);
    for (List<Long> edge : PROFILING.edgesOfKind(COMPLETE)) {
      assertNotEquals(
          (long) resumed.get(), edge.get(1), "edge into the resumed coroutine: " + edge);
    }
  }
}
