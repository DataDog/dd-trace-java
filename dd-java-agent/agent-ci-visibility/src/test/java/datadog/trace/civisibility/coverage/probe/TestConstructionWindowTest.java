package datadog.trace.civisibility.coverage.probe;

import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.FIXTURES;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.join;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.referenceLinesOfEachWorker;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.run;
import static datadog.trace.civisibility.coverage.probe.TestWindow.sharedLines;
import static datadog.trace.civisibility.coverage.probe.TestWindow.union;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.coverage.CoverageWindow;
import datadog.trace.api.civisibility.coverage.SharedPart;
import datadog.trace.api.civisibility.coverage.SuiteSetupWindow;
import datadog.trace.api.civisibility.coverage.TestPreparationWindow;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** A test's preparation takes what ran while the framework constructed its object for the test. */
@ExtendWith(NoDroppedEntries.class)
class TestConstructionWindowTest {

  /** Reference lines of each worker run alone. */
  private static final List<Map<String, BitSet>> WORKER_LINES = new ArrayList<>();

  @BeforeAll
  static void recordReferenceLines() {
    WORKER_LINES.addAll(referenceLinesOfEachWorker());
    TestPreparationWindow.enable();
  }

  @Test
  void aRowGetsItsConstructionAndTheTemplateSetupDoesNot() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    Object row = new Object();
    SuiteSetupWindow.open(template, null, true, true);
    run(loader, 0);
    construct(loader, row, 1);
    SuiteSetupWindow.handOver(template);
    Map<String, BitSet> rowLines = runTest(loader, row, template, 2);
    SuiteSetupWindow.endEnumeration();
    SuiteSetupWindow.finish(template);

    assertEquals(union(WORKER_LINES.get(0), WORKER_LINES.get(1), WORKER_LINES.get(2)), rowLines);
    assertEquals(WORKER_LINES.get(0), sharedLines(loader, SharedPart.SUITE_SETUP));
    assertTrue(sharedLines(loader, SharedPart.UNOWNED).isEmpty());
  }

  @Test
  void eachRowGetsItsOwnConstructionOnly() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    Object firstRow = new Object();
    Object secondRow = new Object();
    SuiteSetupWindow.open(template, null, true, true);
    construct(loader, firstRow, 0);
    SuiteSetupWindow.handOver(template);
    Map<String, BitSet> firstRowLines = runTest(loader, firstRow, template, -1);
    // run one at a time, the template constructs a row once the row before it reported
    construct(loader, secondRow, 1);
    SuiteSetupWindow.handOver(template);
    Map<String, BitSet> secondRowLines = runTest(loader, secondRow, template, 2);
    SuiteSetupWindow.endEnumeration();
    SuiteSetupWindow.finish(template);

    assertEquals(WORKER_LINES.get(0), firstRowLines);
    assertEquals(union(WORKER_LINES.get(1), WORKER_LINES.get(2)), secondRowLines);
    assertTrue(sharedLines(loader, SharedPart.SUITE_SETUP).isEmpty());
    assertTrue(sharedLines(loader, SharedPart.UNOWNED).isEmpty());
  }

  @Test
  void aRowPreparedOnAnotherThreadGetsItsConstruction() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    Object row = new Object();
    SuiteSetupWindow.open(template, null, true, true);
    construct(loader, row, 1);
    SuiteSetupWindow.handOver(template);
    // with parallel execution, a worker thread prepares and runs the row
    AtomicReference<Map<String, BitSet>> rowLines = new AtomicReference<>();
    Thread worker = new Thread(() -> rowLines.set(runTest(loader, row, template, 2)));
    worker.start();
    join(worker);
    SuiteSetupWindow.endEnumeration();
    SuiteSetupWindow.finish(template);

    assertEquals(union(WORKER_LINES.get(1), WORKER_LINES.get(2)), rowLines.get());
    assertTrue(sharedLines(loader, SharedPart.UNOWNED).isEmpty());
  }

  @Test
  void aRowSkippedBeforeItStartsGivesItsConstructionToShared() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object row = new Object();
    construct(loader, row, 1);
    TestPreparationWindow.open(row, null);
    // no test window takes the preparation
    TestPreparationWindow.discard();

    assertEquals(WORKER_LINES.get(1), sharedLines(loader, SharedPart.UNOWNED));
  }

  @Test
  void theConstructionOfARowThatIsNeverPreparedGoesToShared() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    SuiteSetupWindow.open(template, null, true, true);
    construct(loader, new Object(), 1);
    SuiteSetupWindow.finish(template);
    TestPreparationWindow.discardConstructionHits();

    assertEquals(WORKER_LINES.get(1), sharedLines(loader, SharedPart.UNOWNED));
    assertTrue(sharedLines(loader, SharedPart.SUITE_SETUP).isEmpty());
  }

  @Test
  void aConstructorThatThrowsGivesWhatItRanToSharedAndTheSetupResumes() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    SuiteSetupWindow.open(template, null, true, true);
    TestPreparationWindow.openConstruction();
    run(loader, 1);
    // the constructor threw, so its window stays open until the template finishes
    TestPreparationWindow.discardOpenConstruction();
    run(loader, 0);
    SuiteSetupWindow.finish(template);

    assertEquals(WORKER_LINES.get(1), sharedLines(loader, SharedPart.UNOWNED));
    assertEquals(WORKER_LINES.get(0), sharedLines(loader, SharedPart.SUITE_SETUP));
  }

  @Test
  void aWindowLeftOpenByAnEarlierConstructionGoesToShared() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object row = new Object();
    CoverageWindow leftOpen = TestPreparationWindow.openConstruction();
    run(loader, 1);
    CoverageWindow window = TestPreparationWindow.openConstruction();
    run(loader, 2);
    // the window left open was given to Shared, so closing it does nothing
    TestPreparationWindow.closeConstruction(leftOpen, row);
    TestPreparationWindow.closeConstruction(window, row);
    Map<String, BitSet> rowLines = runTest(loader, row, null, -1);

    assertEquals(WORKER_LINES.get(2), rowLines);
    assertEquals(WORKER_LINES.get(1), sharedLines(loader, SharedPart.UNOWNED));
  }

  @Test
  void aCopyThatIsEqualToTheRowDoesNotTakeItsConstruction() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object row = new SameUniqueId();
    Object copy = new SameUniqueId();
    construct(loader, row, 1);
    // the tracer copies the row before it first runs, which computes its display name again
    construct(loader, copy, 2);
    TestPreparationWindow.discardConstructionHits(copy);
    Map<String, BitSet> rowLines = runTest(loader, row, null, -1);

    assertEquals(WORKER_LINES.get(1), rowLines);
    assertEquals(WORKER_LINES.get(2), sharedLines(loader, SharedPart.UNOWNED));
  }

  @Test
  void aRowBuiltWhileATestRunsStaysWithThatTest() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    TestPreparationWindow.open(new Object(), null);
    TestWindow test = new TestWindow(TestPreparationWindow.detach());
    Map<String, BitSet> testLines;
    try {
      // the test runs a test engine, which builds a row of its own
      construct(loader, new Object(), 1);
      run(loader, 2);
    } finally {
      testLines = test.closeAndCollect();
    }
    TestPreparationWindow.discardConstructionHits();

    assertEquals(union(WORKER_LINES.get(1), WORKER_LINES.get(2)), testLines);
    assertTrue(sharedLines(loader, SharedPart.UNOWNED).isEmpty());
  }

  /** Equal to every other instance, as JUnit's descriptors with the same unique id are. */
  private static final class SameUniqueId {
    @Override
    public boolean equals(Object other) {
      return other instanceof SameUniqueId;
    }

    @Override
    public int hashCode() {
      return 1;
    }
  }

  /** Constructs a test's object the way JUnit 5 constructs a row, running {@code worker}. */
  private static void construct(ClassLoader loader, Object test, int worker) {
    CoverageWindow window = TestPreparationWindow.openConstruction();
    run(loader, worker);
    TestPreparationWindow.closeConstruction(window, test);
  }

  /**
   * Prepares {@code test}, then starts it and runs {@code worker} (-1 runs nothing).
   *
   * @return its own lines and the setup lines it is credited with
   */
  private static Map<String, BitSet> runTest(
      ClassLoader loader, Object test, @Nullable Object suite, int worker) {
    TestPreparationWindow.open(test, suite);
    TestPreparationWindow preparation = TestPreparationWindow.detach();
    TestWindow window = new TestWindow(preparation);
    Map<String, BitSet> lines;
    try {
      if (worker >= 0) {
        run(loader, worker);
      }
    } finally {
      lines = SuiteSetupWindowTest.report(window, preparation);
    }
    return lines;
  }
}
