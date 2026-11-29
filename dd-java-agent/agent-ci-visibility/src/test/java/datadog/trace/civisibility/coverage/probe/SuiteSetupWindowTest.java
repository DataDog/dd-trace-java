package datadog.trace.civisibility.coverage.probe;

import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.FIXTURES;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.await;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.join;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.referenceLinesOfEachWorker;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.run;
import static datadog.trace.civisibility.coverage.probe.TestWindow.sharedLines;
import static datadog.trace.civisibility.coverage.probe.TestWindow.union;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.coverage.SharedPart;
import datadog.trace.api.civisibility.coverage.SuiteSetupWindow;
import datadog.trace.api.civisibility.coverage.TestPreparationWindow;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * How {@link SuiteSetupWindow} credits a suite's setup, its tests' preparation and, unless {@link
 * SuiteSetupWindow#ENUMERATION_PROPERTY} turns it off, a test template's enumeration.
 */
@ExtendWith(NoDroppedEntries.class)
class SuiteSetupWindowTest {

  /** Reference lines of each worker run alone. */
  private static final List<Map<String, BitSet>> WORKER_LINES = new ArrayList<>();

  @BeforeAll
  static void recordReferenceLines() {
    WORKER_LINES.addAll(referenceLinesOfEachWorker());
    System.clearProperty(SuiteSetupWindow.ENUMERATION_PROPERTY);
    TestPreparationWindow.enable();
  }

  @Test
  void eachTestOfASuiteGetsItsSetupButNotItsTeardown() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object suite = new Object();
    // a suite without setup of its own passes on the setup of the suite around it
    Object nested = new Object();
    SuiteSetupWindow.open(suite, null, true, false);
    run(loader, 0);
    SuiteSetupWindow.handOver(suite);
    SuiteSetupWindow.open(nested, suite, false, false);
    SuiteSetupWindow.handOver(nested);

    List<Map<String, BitSet>> testLines = new ArrayList<>();
    for (int test = 0; test < 2; test++) {
      testLines.add(runTest(loader, nested, -1, 1));
    }
    SuiteSetupWindow.finish(nested);
    run(loader, 2);
    SuiteSetupWindow.finish(suite);

    Map<String, BitSet> expected = union(WORKER_LINES.get(0), WORKER_LINES.get(1));
    assertEquals(expected, testLines.get(0));
    assertEquals(expected, testLines.get(1));
    assertEquals(WORKER_LINES.get(0), sharedLines(loader, SharedPart.SUITE_SETUP));
    assertEquals(WORKER_LINES.get(2), sharedLines(loader, SharedPart.UNOWNED));
  }

  @Test
  void aTestGetsTheSetupOfEverySuiteAroundIt() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object suite = new Object();
    Object nested = new Object();
    SuiteSetupWindow.open(suite, null, true, false);
    run(loader, 0);
    SuiteSetupWindow.handOver(suite);
    SuiteSetupWindow.open(nested, suite, true, false);
    run(loader, 1);
    SuiteSetupWindow.handOver(nested);

    Map<String, BitSet> testLines = runTest(loader, nested, -1, 2);
    SuiteSetupWindow.finish(nested);
    SuiteSetupWindow.finish(suite);

    assertEquals(union(WORKER_LINES.get(0), WORKER_LINES.get(1), WORKER_LINES.get(2)), testLines);
    assertSuiteSetupOnly(union(WORKER_LINES.get(0), WORKER_LINES.get(1)), loader);
  }

  @Test
  void aSuiteThatStartsNoChildGivesItsLinesToSharedOnly() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object suite = new Object();
    SuiteSetupWindow.open(suite, null, true, false);
    run(loader, 0);
    SuiteSetupWindow.finish(suite);

    TestPreparationWindow.open(null, suite);
    TestPreparationWindow preparation = TestPreparationWindow.detach();
    assertNull(preparation.suiteSetupHits());
    new TestWindow(preparation).closeAndCollect();
    assertSuiteSetupOnly(WORKER_LINES.get(0), loader);
  }

  @Test
  void theFirstTestsPreparationIsItsOwn() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object suite = new Object();
    SuiteSetupWindow.open(suite, null, true, false);
    run(loader, 0);
    SuiteSetupWindow.handOver(suite);

    // the first test instance builds a fixture that later instances reuse
    Map<String, BitSet> firstTestLines = runTest(loader, suite, 1, -1);
    Map<String, BitSet> secondTestLines = runTest(loader, suite, -1, 2);
    SuiteSetupWindow.finish(suite);

    assertEquals(union(WORKER_LINES.get(0), WORKER_LINES.get(1)), firstTestLines);
    assertEquals(union(WORKER_LINES.get(0), WORKER_LINES.get(2)), secondTestLines);
    assertSuiteSetupOnly(WORKER_LINES.get(0), loader);
  }

  @Test
  void aTestOfAnotherSuiteOnTheSameThreadGetsNoneOfTheSetup() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object suite = new Object();
    Object otherSuite = new Object();
    SuiteSetupWindow.open(suite, null, true, false);
    run(loader, 0);
    SuiteSetupWindow.handOver(suite);

    // with parallel execution, the thread can run another suite's test before a child of its own
    Map<String, BitSet> otherTestLines = runTest(loader, otherSuite, 1, -1);
    Map<String, BitSet> testLines = runTest(loader, suite, -1, 2);
    SuiteSetupWindow.finish(suite);

    assertEquals(WORKER_LINES.get(1), otherTestLines);
    assertEquals(union(WORKER_LINES.get(0), WORKER_LINES.get(2)), testLines);
    assertSuiteSetupOnly(WORKER_LINES.get(0), loader);
  }

  @Test
  void withTheSwitchOffATemplateGivesItsLaterEnumerationToNoRow() {
    withEnumerationProperty(
        "false",
        () -> {
          FixtureLoader loader = new FixtureLoader(null, FIXTURES);
          Object template = new Object();
          SuiteSetupWindow.open(template, null, true, true);
          run(loader, 0);
          SuiteSetupWindow.handOver(template);
          Map<String, BitSet> firstRowLines = runTest(loader, template, -1, 2);
          run(loader, 1);
          SuiteSetupWindow.handOver(template);
          Map<String, BitSet> secondRowLines = runTest(loader, template, -1, 2);
          SuiteSetupWindow.endEnumeration();
          SuiteSetupWindow.finish(template);

          Map<String, BitSet> expected = union(WORKER_LINES.get(0), WORKER_LINES.get(2));
          assertEquals(expected, firstRowLines);
          assertEquals(expected, secondRowLines);
          assertEquals(WORKER_LINES.get(0), sharedLines(loader, SharedPart.SUITE_SETUP));
          assertEquals(WORKER_LINES.get(1), sharedLines(loader, SharedPart.UNOWNED));
        });
  }

  @Test
  void theEnumerationHitsOfARowAreWhatTheEnumerationRanBeforeItReported() {
    withEnumerationProperty(
        "true",
        () -> {
          FixtureLoader loader = new FixtureLoader(null, FIXTURES);
          Object template = new Object();
          SuiteSetupWindow.open(template, null, true, true);
          run(loader, 0);
          SuiteSetupWindow.handOver(template);
          // one at a time, a row reports before the template yields the next one; a coverage store
          // holds such a report until the enumeration ended (see TemplateRowReportTest)
          Map<String, BitSet> firstRowLines = runTest(loader, template, -1, 2);
          run(loader, 1);
          SuiteSetupWindow.handOver(template);
          Map<String, BitSet> secondRowLines = runTest(loader, template, -1, 2);
          SuiteSetupWindow.endEnumeration();
          SuiteSetupWindow.finish(template);

          assertEquals(union(WORKER_LINES.get(0), WORKER_LINES.get(2)), firstRowLines);
          assertEquals(
              union(WORKER_LINES.get(0), WORKER_LINES.get(1), WORKER_LINES.get(2)), secondRowLines);
          assertSuiteSetupOnly(union(WORKER_LINES.get(0), WORKER_LINES.get(1)), loader);
        });
  }

  @Test
  void rowsThatReportAfterTheEnumerationGetAllOfIt() {
    withEnumerationProperty(
        "true",
        () -> {
          FixtureLoader loader = new FixtureLoader(null, FIXTURES);
          Object template = new Object();
          CountDownLatch enumerated = new CountDownLatch(1);
          SuiteSetupWindow.open(template, null, true, true);
          run(loader, 0);
          SuiteSetupWindow.handOver(template);
          // run concurrently, the rows report once the template yielded them all
          ConcurrentRow firstRow = new ConcurrentRow(template, enumerated);
          run(loader, 1);
          SuiteSetupWindow.handOver(template);
          ConcurrentRow secondRow = new ConcurrentRow(template, enumerated);
          run(loader, 2);
          SuiteSetupWindow.endEnumeration();
          enumerated.countDown();

          Map<String, BitSet> enumeration =
              union(WORKER_LINES.get(0), WORKER_LINES.get(1), WORKER_LINES.get(2));
          assertEquals(enumeration, firstRow.lines());
          assertEquals(enumeration, secondRow.lines());
          SuiteSetupWindow.finish(template);
          assertSuiteSetupOnly(enumeration, loader);
        });
  }

  @Test
  void aSuiteThatStartsOnTheThreadEndsTheEnumeration() {
    withEnumerationProperty(
        "true",
        () -> {
          FixtureLoader loader = new FixtureLoader(null, FIXTURES);
          Object template = new Object();
          Object otherSuite = new Object();
          SuiteSetupWindow.open(template, null, true, true);
          SuiteSetupWindow.handOver(template);
          // a thread that waits for the rows can run another suite meanwhile
          SuiteSetupWindow.open(otherSuite, null, true, false);
          run(loader, 1);
          SuiteSetupWindow.handOver(otherSuite);
          Map<String, BitSet> otherTestLines = runTest(loader, otherSuite, -1, -1);
          SuiteSetupWindow.finish(otherSuite);
          Map<String, BitSet> rowLines = runTest(loader, template, -1, 2);
          SuiteSetupWindow.finish(template);

          assertEquals(WORKER_LINES.get(1), otherTestLines);
          assertEquals(WORKER_LINES.get(2), rowLines);
          assertSuiteSetupOnly(WORKER_LINES.get(1), loader);
        });
  }

  @Test
  void aSuiteThatStartsInsideARowLeavesTheEnumerationOpen() {
    withEnumerationProperty(
        "true",
        () -> {
          FixtureLoader loader = new FixtureLoader(null, FIXTURES);
          Object template = new Object();
          Object nestedSuite = new Object();
          SuiteSetupWindow.open(template, null, true, true);
          SuiteSetupWindow.handOver(template);
          // the row runs a test engine, whose suite starts inside the row's window
          TestPreparationWindow.open(null, template);
          TestPreparationWindow preparation = TestPreparationWindow.detach();
          TestWindow row = new TestWindow(preparation);
          SuiteSetupWindow.open(nestedSuite, null, true, false);
          run(loader, 2);
          SuiteSetupWindow.finish(nestedSuite);
          Map<String, BitSet> firstRowLines = report(row, preparation);
          run(loader, 1);
          SuiteSetupWindow.handOver(template);
          Map<String, BitSet> secondRowLines = runTest(loader, template, -1, -1);
          SuiteSetupWindow.endEnumeration();
          SuiteSetupWindow.finish(template);

          assertEquals(WORKER_LINES.get(2), firstRowLines);
          assertEquals(WORKER_LINES.get(1), secondRowLines);
          assertSuiteSetupOnly(WORKER_LINES.get(1), loader);
        });
  }

  /** Runs a test with the switch of test templates' enumeration set to {@code value}. */
  private static void withEnumerationProperty(String value, Runnable test) {
    System.setProperty(SuiteSetupWindow.ENUMERATION_PROPERTY, value);
    TestPreparationWindow.enable();
    try {
      test.run();
    } finally {
      System.clearProperty(SuiteSetupWindow.ENUMERATION_PROPERTY);
      TestPreparationWindow.enable();
    }
  }

  /** Shared has {@code setupLines} in its suite setup part and nothing in its unowned part. */
  private static void assertSuiteSetupOnly(Map<String, BitSet> setupLines, ClassLoader loader) {
    assertEquals(setupLines, sharedLines(loader, SharedPart.SUITE_SETUP));
    assertTrue(sharedLines(loader, SharedPart.UNOWNED).isEmpty());
  }

  /**
   * Runs a test of {@code suite} the way the JUnit 5 integration sees it: the test is prepared,
   * running {@code preparationWorker}, then starts and runs {@code worker} (-1 runs nothing).
   *
   * @return its own lines and the setup lines it is credited with
   */
  private static Map<String, BitSet> runTest(
      ClassLoader loader, Object suite, int preparationWorker, int worker) {
    TestPreparationWindow.open(null, suite);
    if (preparationWorker >= 0) {
      run(loader, preparationWorker);
    }
    TestPreparationWindow preparation = TestPreparationWindow.detach();
    TestWindow test = new TestWindow(preparation);
    Map<String, BitSet> lines;
    try {
      if (worker >= 0) {
        run(loader, worker);
      }
    } finally {
      lines = report(test, preparation);
    }
    return lines;
  }

  /** Closes a test's window: its own lines and the setup lines it is credited with. */
  static Map<String, BitSet> report(TestWindow test, TestPreparationWindow preparation) {
    List<Map<String, BitSet>> parts = new ArrayList<>();
    parts.add(test.closeAndCollect());
    SuiteSetupWindow.Hits suiteSetupHits = preparation.suiteSetupHits();
    for (SuiteSetupWindow.Hits setup = suiteSetupHits; setup != null; setup = setup.outer) {
      parts.add(TestWindow.lines(setup.hits));
    }
    parts.add(TestWindow.lines(SuiteSetupWindow.enumerationHits(suiteSetupHits)));
    return union(parts);
  }

  /** A row prepared on a thread of its own, which reports once {@code release} opens. */
  private static final class ConcurrentRow {
    private final AtomicReference<Map<String, BitSet>> lines = new AtomicReference<>();
    private final Thread thread;

    ConcurrentRow(Object template, CountDownLatch release) {
      CountDownLatch prepared = new CountDownLatch(1);
      thread =
          new Thread(() -> {
            TestPreparationWindow.open(null, template);
            TestPreparationWindow preparation = TestPreparationWindow.detach();
            TestWindow test = new TestWindow(preparation);
            prepared.countDown();
            await(release);
            lines.set(report(test, preparation));
          });
      thread.start();
      await(prepared);
    }

    Map<String, BitSet> lines() {
      join(thread);
      return lines.get();
    }
  }
}
