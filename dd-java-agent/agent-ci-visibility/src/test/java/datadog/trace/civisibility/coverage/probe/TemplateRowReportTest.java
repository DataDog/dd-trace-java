package datadog.trace.civisibility.coverage.probe;

import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.await;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.join;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.referenceLinesOfEachWorker;
import static datadog.trace.civisibility.coverage.probe.TestWindow.union;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.DDTraceId;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.coverage.SuiteSetupWindow;
import datadog.trace.api.civisibility.coverage.TestPreparationWindow;
import datadog.trace.api.civisibility.coverage.TestReport;
import datadog.trace.api.civisibility.coverage.TestReportFileEntry;
import datadog.trace.api.civisibility.telemetry.NoOpMetricCollector;
import datadog.trace.civisibility.coverage.probe.fixtures.DataSourceWorkload;
import datadog.trace.civisibility.source.SourcePathResolver;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * A row of a test template is credited with all of the template's enumeration, where the template
 * computes the arguments of its rows from a data source: a row that reports before the enumeration
 * ended waits for it, and a carrier span then carries the row's one record.
 */
@ExtendWith(NoDroppedEntries.class)
class TemplateRowReportTest {

  static final String FIXTURES = DataSourceWorkload.class.getName();
  private static final String LATER_ARGUMENTS = FIXTURES + "$LaterArguments";

  private static final int ROWS = 3;
  private static final DDTraceId SESSION = DDTraceId.from(7);
  private static final Long SUITE = 8L;

  /** Resolves each file to the path that reference lines name it by. */
  static final SourcePathResolver EVERY_FILE =
      new SourcePathResolver() {
        @Override
        public Collection<String> getSourcePaths(@Nonnull Class<?> c) {
          return emptyList(); // source files resolve lines by path
        }

        @Override
        public Collection<String> getResourcePaths(@Nullable String relativePath) {
          return relativePath != null ? singletonList(relativePath) : emptyList();
        }
      };

  /** The argument that each pull of the data source computes, and the reference lines it ran. */
  private static final int[] ARGUMENTS = new int[ROWS];

  private static final List<Map<String, BitSet>> PULL_LINES = new ArrayList<>();

  /** Reference lines of each row run with its argument. */
  private static final List<Map<String, BitSet>> ROW_LINES = new ArrayList<>();

  /** Reference lines of the initializer of the class that only later pulls use. */
  private static Map<String, BitSet> laterArgumentsInitLines;

  /** Reference lines of each worker of the workload that a suite's setup runs. */
  private static List<Map<String, BitSet>> setupLines;

  private final CoverageStore.Factory factory =
      new ProbeCoverageStore.Factory(NoOpMetricCollector.INSTANCE, EVERY_FILE);

  private CarrierSpans carrierSpans;

  @BeforeAll
  static void recordReferenceLines() throws Exception {
    ReferenceLines.drain();
    FixtureLoader reference = new FixtureLoader(ReferenceLines::instrument, FIXTURES);
    for (int row = 0; row < ROWS; row++) {
      ARGUMENTS[row] = pull(reference, row);
      PULL_LINES.add(ReferenceLines.drain());
      runRow(reference, ARGUMENTS[row]);
      ROW_LINES.add(ReferenceLines.drain());
    }
    Class.forName(LATER_ARGUMENTS, true, new FixtureLoader(ReferenceLines::instrument, FIXTURES));
    laterArgumentsInitLines = ReferenceLines.drain();
    setupLines = referenceLinesOfEachWorker();
    // the enumeration is credited unless the switch turns it off
    System.clearProperty(SuiteSetupWindow.ENUMERATION_PROPERTY);
    TestPreparationWindow.enable();
  }

  @BeforeEach
  void recordCarrierSpans() {
    carrierSpans = new CarrierSpans();
  }

  @AfterEach
  void restoreTracer() {
    carrierSpans.close();
  }

  @Test
  void byDefaultEachRowIsCreditedWithAllPullsOnceTheEnumerationEnds() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    SuiteSetupWindow.open(template, null, true, true);
    for (int row = 0; row < ROWS; row++) {
      // the template's setup computes the first argument, its enumeration the later ones
      pull(loader, row);
      SuiteSetupWindow.handOver(template);
      ProbeCoverageStore store = startRow(template);
      runRow(loader, ARGUMENTS[row]);
      // one at a time, each row reports before the template computes the next argument
      assertTrue(store.report(SESSION, SUITE, spanId(row)));
      assertNull(store.getReport(), "the row's own span carries no record");
      assertEquals(ProbeCoverageStore.THEORY_ROWS, store.getDataSourceScope());
    }
    assertTrue(carrierSpans.carried().isEmpty());
    SuiteSetupWindow.endEnumeration();
    SuiteSetupWindow.finish(template);

    List<CoverageStore> carried = carrierSpans.carried();
    assertEquals(ROWS, carried.size());
    assertEquals(1, carrierSpans.traces());
    assertTrue(carrierSpans.allFinishedAsCarriers());
    for (int row = 0; row < ROWS; row++) {
      TestReport report = carried.get(row).getReport();
      assertEquals(SESSION, report.getTestSessionId());
      assertEquals(SUITE, report.getTestSuiteId());
      assertEquals(spanId(row), report.getSpanId());
      assertEquals(union(pulls(ROWS), ROW_LINES.get(row)), lines(report));
    }
    // the first row gets the initializer of a class that only later pulls used
    assertContains(lines(carried.get(0).getReport()), laterArgumentsInitLines);
  }

  @Test
  void aRowSkippedBeforeItStartsGetsNoneOfTheEnumerationAtOnce() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    SuiteSetupWindow.open(template, null, true, true);
    pull(loader, 0);
    SuiteSetupWindow.handOver(template);
    // skipped before it starts: its preparation, which carries the setup, goes to Shared
    TestPreparationWindow.open(null, template);
    TestPreparationWindow.discard();
    ProbeCoverageStore skipped = (ProbeCoverageStore) factory.create(null);
    runRow(loader, ARGUMENTS[0]);
    assertTrue(skipped.report(SESSION, SUITE, spanId(0)));
    TestReport report = skipped.getReport();
    pull(loader, 1);
    SuiteSetupWindow.handOver(template);
    SuiteSetupWindow.endEnumeration();
    SuiteSetupWindow.finish(template);

    assertEquals(ROW_LINES.get(0), lines(report));
    assertNull(skipped.getDataSourceScope());
    assertTrue(carrierSpans.carried().isEmpty());
  }

  @Test
  void aRowThatStartsAndThenSkipsItselfIsCreditedLikeAnyRow() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    SuiteSetupWindow.open(template, null, true, true);
    pull(loader, 0);
    SuiteSetupWindow.handOver(template);
    ProbeCoverageStore aborted = startRow(template);
    runRow(loader, ARGUMENTS[0]);
    // the row stopped on a failed assumption, and the store reports skipped tests too
    assertTrue(aborted.reportsSkippedTests());
    assertTrue(aborted.report(SESSION, SUITE, spanId(0)));
    pull(loader, 1);
    SuiteSetupWindow.handOver(template);
    SuiteSetupWindow.endEnumeration();
    SuiteSetupWindow.finish(template);

    assertNull(aborted.getReport());
    assertEquals(ProbeCoverageStore.THEORY_ROWS, aborted.getDataSourceScope());
    assertEquals(union(pulls(2), ROW_LINES.get(0)), lines(onlyCarried().getReport()));
  }

  @Test
  void aTestOfTheTemplatesClassIsNotHeld() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES, ConcurrentWorkloads.FIXTURES);
    Object testClass = new Object();
    Object template = new Object();
    SuiteSetupWindow.open(testClass, null, true, false);
    ConcurrentWorkloads.run(loader, 0);
    SuiteSetupWindow.handOver(testClass);
    SuiteSetupWindow.open(template, testClass, true, true);
    pull(loader, 0);
    SuiteSetupWindow.handOver(template);
    ProbeCoverageStore row = startRow(template);
    runRow(loader, ARGUMENTS[0]);
    assertTrue(row.report(SESSION, SUITE, spanId(0)));
    // with parallel execution, another thread runs a test of the class while the template
    // enumerates
    AtomicReference<TestReport> testReport = new AtomicReference<>();
    AtomicReference<String> testScope = new AtomicReference<>();
    Thread other =
        new Thread(() -> {
          TestPreparationWindow.open(null, testClass);
          ProbeCoverageStore test = (ProbeCoverageStore) factory.create(null);
          runRow(loader, ARGUMENTS[1]);
          test.report(SESSION, SUITE, spanId(1));
          testReport.set(test.getReport());
          testScope.set(test.getDataSourceScope());
        });
    other.start();
    join(other);
    pull(loader, 1);
    SuiteSetupWindow.handOver(template);
    SuiteSetupWindow.endEnumeration();
    SuiteSetupWindow.finish(template);
    SuiteSetupWindow.finish(testClass);

    assertEquals(union(setupLines.get(0), ROW_LINES.get(1)), lines(testReport.get()));
    assertNull(testScope.get());
    TestReport rowReport = onlyCarried().getReport();
    assertEquals(spanId(0), rowReport.getSpanId());
    assertEquals(union(setupLines.get(0), pulls(2), ROW_LINES.get(0)), lines(rowReport));
  }

  @Test
  void rowsThatReportOnceTheEnumerationEndedAreNotHeld() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    CountDownLatch enumerated = new CountDownLatch(1);
    SuiteSetupWindow.open(template, null, true, true);
    // run concurrently, the rows report once the template yielded them all
    List<ConcurrentRow> rows = new ArrayList<>();
    for (int row = 0; row < 2; row++) {
      pull(loader, row);
      SuiteSetupWindow.handOver(template);
      rows.add(new ConcurrentRow(loader, template, row, enumerated));
    }
    SuiteSetupWindow.endEnumeration();
    enumerated.countDown();

    for (int row = 0; row < 2; row++) {
      assertEquals(union(pulls(2), ROW_LINES.get(row)), lines(rows.get(row).report()));
    }
    SuiteSetupWindow.finish(template);
    assertTrue(carrierSpans.carried().isEmpty());
  }

  @Test
  void aHeldRowHasOneRecordWhicheverOfItsSpansIsWrittenFirst() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    SuiteSetupWindow.open(template, null, true, true);
    pull(loader, 0);
    SuiteSetupWindow.handOver(template);
    ProbeCoverageStore row = startRow(template);
    runRow(loader, ARGUMENTS[0]);
    assertTrue(row.report(SESSION, SUITE, spanId(0)));
    pull(loader, 1);
    SuiteSetupWindow.handOver(template);
    SuiteSetupWindow.endEnumeration();
    SuiteSetupWindow.finish(template);

    // the carrier's trace is written before the row's own span
    CoverageStore carrier = onlyCarried();
    TestReport report = carrier.getReport();
    assertNotNull(report);
    assertNull(row.getReport());
    // a trace that is written again carries the same record
    assertSame(report, carrier.getReport());
  }

  @Test
  void aTemplateThatThrowsWhileItEnumeratesSendsItsHeldRowsWhenItFinishes() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    SuiteSetupWindow.open(template, null, true, true);
    pull(loader, 0);
    SuiteSetupWindow.handOver(template);
    ProbeCoverageStore row = startRow(template);
    runRow(loader, ARGUMENTS[0]);
    assertTrue(row.report(SESSION, SUITE, spanId(0)));
    // the data source throws after it ran the next pull's code: the template yields no more rows
    pull(loader, 1);
    assertTrue(carrierSpans.carried().isEmpty());
    SuiteSetupWindow.finish(template);

    assertEquals(union(pulls(2), ROW_LINES.get(0)), lines(onlyCarried().getReport()));
  }

  @Test
  void heldRowsAreSentInTracesOfAtMost64Carriers() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    int rows = CoverageCarriers.RECORDS_PER_TRACE + 1;
    SuiteSetupWindow.open(template, null, true, true);
    for (int row = 0; row < rows; row++) {
      int argument = pull(loader, row);
      SuiteSetupWindow.handOver(template);
      ProbeCoverageStore store = startRow(template);
      runRow(loader, argument);
      assertTrue(store.report(SESSION, SUITE, spanId(row)));
    }
    SuiteSetupWindow.endEnumeration();
    SuiteSetupWindow.finish(template);

    List<CoverageStore> carried = carrierSpans.carried();
    assertEquals(rows, carried.size());
    assertEquals(2, carrierSpans.traces());
    assertTrue(carrierSpans.allFinishedAsCarriers());
    for (int row = 0; row < rows; row++) {
      assertEquals(spanId(row), carried.get(row).getReport().getSpanId());
    }
  }

  @Test
  void aRowHeldByAnEnumerationThatNeverEndedIsSentWhenSharedIsReported() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    Object template = new Object();
    SuiteSetupWindow.open(template, null, true, true);
    pull(loader, 0);
    SuiteSetupWindow.handOver(template);
    ProbeCoverageStore row = startRow(template);
    runRow(loader, ARGUMENTS[0]);
    assertTrue(row.report(SESSION, SUITE, spanId(0)));

    factory.reportShared(SESSION);

    // the carriers of Shared's parts follow the row's
    TestReport report = carrierSpans.carried().get(0).getReport();
    assertEquals(spanId(0), report.getSpanId());
    assertEquals(union(pulls(1), ROW_LINES.get(0)), lines(report));
    int carriedOnceShared = carrierSpans.carried().size();
    SuiteSetupWindow.finish(template);
    assertEquals(carriedOnceShared, carrierSpans.carried().size());
  }

  @Test
  void withTheSwitchOffRowsGetTheFirstPullOnlyAtOnceAndNameNoScope() {
    withEnumerationProperty(
        "false",
        () -> {
          FixtureLoader loader = new FixtureLoader(null, FIXTURES);
          Object template = new Object();
          SuiteSetupWindow.open(template, null, true, true);
          List<TestReport> reports = new ArrayList<>();
          for (int row = 0; row < 2; row++) {
            pull(loader, row);
            SuiteSetupWindow.handOver(template);
            ProbeCoverageStore store = startRow(template);
            runRow(loader, ARGUMENTS[row]);
            assertTrue(store.report(SESSION, SUITE, spanId(row)));
            reports.add(store.getReport());
            assertNull(store.getDataSourceScope());
          }
          SuiteSetupWindow.endEnumeration();
          SuiteSetupWindow.finish(template);

          for (int row = 0; row < 2; row++) {
            assertEquals(union(PULL_LINES.get(0), ROW_LINES.get(row)), lines(reports.get(row)));
          }
          assertTrue(carrierSpans.carried().isEmpty());
        });
  }

  /** Runs a test with the switch of the enumeration set to {@code value}. */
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

  /** Prepares a row of {@code template} on this thread and starts it. */
  private ProbeCoverageStore startRow(Object template) {
    TestPreparationWindow.open(null, template);
    return (ProbeCoverageStore) factory.create(null);
  }

  private CoverageStore onlyCarried() {
    List<CoverageStore> carried = carrierSpans.carried();
    assertEquals(1, carried.size());
    return carried.get(0);
  }

  private static long spanId(int row) {
    return 100 + row;
  }

  /** Computes the argument of a row with the data source that a loader defined. */
  static int pull(ClassLoader loader, int row) {
    return call(loader, "pull", row);
  }

  static void runRow(ClassLoader loader, int argument) {
    call(loader, "row", argument);
  }

  private static int call(ClassLoader loader, String method, int argument) {
    try {
      Class<?> workload = Class.forName(FIXTURES, true, loader);
      return (Integer) workload.getMethod(method, int.class).invoke(null, argument);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  /** The reference lines of the first {@code count} pulls. */
  private static Map<String, BitSet> pulls(int count) {
    return union(PULL_LINES.subList(0, count));
  }

  private static Map<String, BitSet> lines(@Nullable TestReport report) {
    assertNotNull(report);
    Map<String, BitSet> lines = new HashMap<>();
    for (TestReportFileEntry entry : report.getTestReportFileEntries()) {
      lines.put(entry.getSourceFileName(), entry.getCoveredLines());
    }
    return lines;
  }

  private static void assertContains(Map<String, BitSet> lines, Map<String, BitSet> expected) {
    assertFalse(expected.isEmpty(), "no expected lines");
    for (Map.Entry<String, BitSet> entry : expected.entrySet()) {
      BitSet missing = (BitSet) entry.getValue().clone();
      BitSet actual = lines.get(entry.getKey());
      if (actual != null) {
        missing.andNot(actual);
      }
      assertTrue(missing.isEmpty(), "missing lines " + missing + " of " + entry.getKey());
    }
  }

  /** A row prepared and run on a thread of its own, which reports once {@code release} opens. */
  private final class ConcurrentRow {
    private final AtomicReference<TestReport> report = new AtomicReference<>();
    private final Thread thread;

    ConcurrentRow(ClassLoader loader, Object template, int row, CountDownLatch release) {
      CountDownLatch ran = new CountDownLatch(1);
      thread =
          new Thread(() -> {
            ProbeCoverageStore store = startRow(template);
            runRow(loader, ARGUMENTS[row]);
            ran.countDown();
            await(release);
            store.report(SESSION, SUITE, spanId(row));
            report.set(store.getReport());
          });
      thread.start();
      await(ran);
    }

    TestReport report() {
      join(thread);
      return report.get();
    }
  }
}
