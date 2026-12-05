package datadog.trace.instrumentation.kotlin.coroutines;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_PARK_EDGES;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import kotlinx.coroutines.Dispatchers;
import org.junit.jupiter.api.Test;

/**
 * With park edges on, a coroutine resume and the wake of the thread its dispatch unparks are one
 * cause: the resumer gets the resume edge only, and other unparks keep their wake edge.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = PROFILING_CPA_PARK_EDGES, value = "true")
class CoroutineResumeParkEdgeCpaForkedTest extends AbstractCoroutineCpaTest {
  @Test
  void completerOfACoroutineOnTheEventLoopGetsOnlyTheResumeEdge() throws Exception {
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
        completeEdgesFrom(completer.get()),
        "no wake edge into the parked root: " + PROFILING.edges());
  }

  @Test
  void unparkByTheResumedUnconfinedCoroutineKeepsItsWakeEdge() throws Exception {
    AtomicInteger completer = new AtomicInteger(-1);
    AtomicInteger resumed = new AtomicInteger(-1);
    AtomicInteger waiter = new AtomicInteger(-1);
    AtomicReference<Thread> waiterThread = new AtomicReference<>();
    AtomicBoolean go = new AtomicBoolean();
    Runnable recordCompleter = recordTaskInto(completer);
    Runnable recordResumed = recordTaskInto(resumed);
    Runnable recordWaiter = recordTaskInto(waiter);
    Thread root = Thread.currentThread();
    underRoot(() -> {
      executor.execute(() -> {
        recordWaiter.run();
        waiterThread.set(Thread.currentThread());
        while (!go.get()) {
          LockSupport.park(go);
        }
      });
      CpaCoroutineScenarios.launchedAwaitDeferredCompletedBy(
          Dispatchers.getUnconfined(),
          executor,
          () -> {
            awaitEventLoopParked(root);
            sleep(50);
            recordCompleter.run();
          },
          () -> {
            // runs inline in the completer's resume, as the coroutine's task
            recordResumed.run();
            Thread parked = awaitParked(waiterThread);
            go.set(true);
            LockSupport.unpark(parked);
          });
    });

    assertTrue(waiter.get() > ROOT, "waiter task " + waiter);
    assertTrue(resumed.get() > ROOT, "not owned by the root: " + resumed);
    assertTrue(completer.get() > ROOT, "completer task " + completer);
    assertTrue(
        PROFILING.edgesOfKind(COMPLETE).contains(edge(completer.get(), resumed.get(), COMPLETE)),
        "the resume edge: " + PROFILING.edges());
    assertTrue(
        PROFILING.edgesOfKind(COMPLETE).contains(edge(resumed.get(), waiter.get(), COMPLETE)),
        "the coroutine woke the waiter inside the completer's resume: " + PROFILING.edges());
  }

  private static List<List<Long>> completeEdgesFrom(int from) {
    List<List<Long>> matching = new ArrayList<>();
    for (List<Long> e : PROFILING.edgesOfKind(COMPLETE)) {
      if (e.get(0) == from) {
        matching.add(e);
      }
    }
    return matching;
  }

  private static Thread awaitParked(AtomicReference<Thread> thread) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Thread t = thread.get();
      if (t != null && t.getState() == Thread.State.WAITING) {
        return t;
      }
      sleep(1);
    }
    throw new AssertionError("the waiter never parked");
  }
}
