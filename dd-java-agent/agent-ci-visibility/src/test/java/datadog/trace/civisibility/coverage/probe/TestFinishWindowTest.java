package datadog.trace.civisibility.coverage.probe;

import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.FIXTURES;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.await;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.join;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.referenceLinesOfEachWorker;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.run;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.runOnNewThread;
import static datadog.trace.civisibility.coverage.probe.TestWindow.sharedLines;
import static datadog.trace.civisibility.coverage.probe.TestWindow.union;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Once a test finishes, its window stops taking the code of other threads: what they ran for the
 * test before stays with the test, and what they run from then on goes to Shared. The test's own
 * thread is credited until the window closes.
 */
@ExtendWith(NoDroppedEntries.class)
class TestFinishWindowTest {

  private static List<Map<String, BitSet>> workerLines;

  @BeforeAll
  static void setUp() {
    workerLines = referenceLinesOfEachWorker();
  }

  @Test
  void aThreadTheTestCreatedKeepsForTheTestWhatItRanBeforeTheTestFinished() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    TestWindow window = new TestWindow();
    CountDownLatch ranBefore = new CountDownLatch(1);
    CountDownLatch testFinished = new CountDownLatch(1);
    // created while the window is open, so the thread runs its code for the test
    Thread thread =
        new Thread(() -> {
          run(loader, 1);
          ranBefore.countDown();
          await(testFinished);
          run(loader, 2);
        });
    thread.start();
    await(ranBefore);
    window.stopCreditingOtherThreads();
    testFinished.countDown();
    join(thread);
    // moves what the thread hit while the window is still open
    ProbeRecorder.flushShared();
    Map<String, BitSet> lines = window.closeAndCollect();

    assertEquals(workerLines.get(1), lines);
    assertEquals(workerLines.get(2), sharedLines(loader));
  }

  @Test
  void aThreadCreatedAfterTheTestFinishedRunsItsCodeForShared() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    TestWindow window = new TestWindow();
    window.stopCreditingOtherThreads();
    runOnNewThread(loader, 1);
    ProbeRecorder.flushShared();
    Map<String, BitSet> lines = window.closeAndCollect();

    assertTrue(lines.isEmpty());
    assertEquals(workerLines.get(1), sharedLines(loader));
  }

  @Test
  void theTestsOwnThreadIsCreditedUntilTheWindowCloses() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    TestWindow window = new TestWindow();
    run(loader, 0);
    window.stopCreditingOtherThreads();
    run(loader, 1);
    Map<String, BitSet> lines = window.closeAndCollect();

    assertEquals(union(workerLines.get(0), workerLines.get(1)), lines);
    assertTrue(sharedLines(loader).isEmpty());
  }

  @Test
  void stoppingAgainOrAfterTheWindowClosedChangesNothing() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    TestWindow window = new TestWindow();
    run(loader, 0);
    window.stopCreditingOtherThreads();
    window.stopCreditingOtherThreads();
    Map<String, BitSet> lines = window.closeAndCollect();
    window.stopCreditingOtherThreads();

    assertEquals(workerLines.get(0), lines);
    assertTrue(sharedLines(loader).isEmpty());
  }
}
