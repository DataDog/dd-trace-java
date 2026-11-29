package datadog.trace.civisibility.coverage.probe;

import datadog.trace.api.DDTraceId;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.coverage.CoverageProbes;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.coverage.CoverageWindow;
import datadog.trace.api.civisibility.coverage.InstrumentedClass;
import datadog.trace.api.civisibility.coverage.NoOpProbes;
import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import datadog.trace.api.civisibility.coverage.SuiteSetupWindow;
import datadog.trace.api.civisibility.coverage.TestPreparationWindow;
import datadog.trace.api.civisibility.coverage.TestReport;
import datadog.trace.api.civisibility.coverage.TestReportFileEntry;
import datadog.trace.api.civisibility.telemetry.CiVisibilityCountMetric;
import datadog.trace.api.civisibility.telemetry.CiVisibilityDistributionMetric;
import datadog.trace.api.civisibility.telemetry.CiVisibilityMetricCollector;
import datadog.trace.api.civisibility.telemetry.tag.CoverageErrorType;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.civisibility.coverage.CoverageErrors;
import datadog.trace.civisibility.source.SourcePathResolver;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Line coverage of one test, collected by the probes that {@link ProbeClassTransformer} inserts.
 * The window opens when the store is created, taking over the window of the test's preparation (see
 * {@link TestPreparationWindow}), and closes when the test reports. The report adds the setup of
 * the suites the test runs in (see {@link SuiteSetupWindow}), and all of their enumeration, if
 * credited. It is built later, on the thread that serializes it. The report of a test that waits
 * for such an enumeration to end is carried by a span of its own (see {@link CoverageCarriers}),
 * not by the test's span.
 */
public final class ProbeCoverageStore extends CoverageWindow implements CoverageStore {

  /** The data source scope of a test credited with all of its template's enumeration. */
  static final String THEORY_ROWS = "theory-rows";

  private static final Logger log = LoggerFactory.getLogger(ProbeCoverageStore.class);

  private static final AtomicBoolean WARNED_NO_SOURCE_FILE_FOUND = new AtomicBoolean();

  private static final SuiteSetupWindow.HeldReport.Sender HELD_REPORT_SENDER =
      ProbeCoverageStore::sendHeldReports;

  /** The reports held now, and the probe words of their tests' own hits. */
  private static final AtomicLong HELD_REPORTS = new AtomicLong();

  private static final AtomicLong HELD_WORDS = new AtomicLong();

  private final CiVisibilityMetricCollector metrics;
  private final SourceFiles sourceFiles;
  @Nullable private final SuiteSetupWindow.Hits suiteSetupHits;

  // guards the fields below, which the test thread sets and the serializing thread reads
  private final Object reportLock = new Object();
  private List<ClassHits> hits;
  private List<ClassHits> enumerationHits = Collections.emptyList();
  private DDTraceId testSessionId;
  private Long testSuiteId;
  private long testSpanId;
  private TestReport report;
  private boolean reportFailed;

  /** Set if the report waited for enumerations to end; a carrier span then carries it. */
  @Nullable private HeldTestReport heldReport;

  private ProbeCoverageStore(
      CiVisibilityMetricCollector metrics,
      SourceFiles sourceFiles,
      @Nullable TestPreparationWindow preparation) {
    super(preparation);
    this.metrics = metrics;
    this.sourceFiles = sourceFiles;
    this.suiteSetupHits = preparation != null ? preparation.suiteSetupHits() : null;
  }

  @Override
  public CoverageProbes getProbes() {
    return NoOpProbes.INSTANCE;
  }

  @Override
  public boolean report(DDTraceId testSessionId, Long testSuiteId, long testSpanId) {
    // closing collects from other threads, so no lock is held meanwhile
    List<ClassHits> closedHits = close();
    synchronized (reportLock) {
      if (hits == null) {
        hits = closedHits;
        this.testSessionId = testSessionId;
        this.testSuiteId = testSuiteId;
        this.testSpanId = testSpanId;
        if (SuiteSetupWindow.creditsEnumeration(suiteSetupHits)) {
          HeldTestReport held = new HeldTestReport(this, closedHits);
          if (SuiteSetupWindow.hold(suiteSetupHits, held)) {
            heldReport = held;
            held.count();
          }
        }
        if (heldReport == null) {
          // the enumerations the test is credited with, if any, ended
          enumerationHits = SuiteSetupWindow.enumerationHits(suiteSetupHits);
        }
      }
      // a held report gets the lines of its enumerations once they end
      return heldReport != null || hasLines();
    }
  }

  /** Holds {@link #reportLock}. */
  private boolean hasLines() {
    // the hits are released once reported
    return report != null
        || !hits.isEmpty()
        || !enumerationHits.isEmpty()
        || SuiteSetupWindow.hasHits(suiteSetupHits);
  }

  /**
   * A test that skipped itself ran code first; a test skipped before it started has an empty
   * window.
   */
  @Override
  public boolean reportsSkippedTests() {
    return true;
  }

  @Override
  public String getCollectorName() {
    return "probes";
  }

  /**
   * A test skipped before it started has no setup hits, so it is not credited with an enumeration
   * either.
   */
  @Nullable
  @Override
  public String getDataSourceScope() {
    return SuiteSetupWindow.creditsEnumeration(suiteSetupHits) ? THEORY_ROWS : null;
  }

  @Override
  public void setTestTraceId(DDTraceId testTraceId) {
    bindTrace(testTraceId);
  }

  @Override
  public void stopCreditingOtherThreads() {
    stopTakingOtherThreads();
  }

  @Override
  public void discard() {
    List<ClassHits> closedHits = close();
    synchronized (reportLock) {
      if (hits == null) {
        hits = Collections.emptyList();
        ProbeRecorder.addSharedHits(closedHits);
      }
    }
  }

  @Nullable
  @Override
  public TestReport getReport() {
    synchronized (reportLock) {
      // a held report is carried by a span of its own
      return heldReport == null ? buildReportOnce() : null;
    }
  }

  /** The report that the span carrying the held report asks for. */
  @Nullable
  private TestReport buildHeldReport(HeldTestReport held) {
    synchronized (reportLock) {
      held.countAsBuilt();
      return buildReportOnce();
    }
  }

  /** Holds {@link #reportLock}. */
  @Nullable
  private TestReport buildReportOnce() {
    if (report == null && !reportFailed && testSessionId != null) {
      if (heldReport != null) {
        // the enumerations ended, so this is all of them
        enumerationHits = SuiteSetupWindow.enumerationHits(suiteSetupHits);
      }
      if (hasLines()) {
        try {
          report = buildReport();
        } catch (Throwable error) {
          // this runs where the test's span is written, which an error must not keep from the
          // intake
          reportFailed = true;
          PatcherStats.count("probes: coverage reports that could not be built");
          CoverageErrors.log("build the code coverage report", "test span " + testSpanId, error);
        }
        // the report holds the lines, and the store lives until the test's span is written
        hits = Collections.emptyList();
        enumerationHits = Collections.emptyList();
      }
    }
    return report;
  }

  private TestReport buildReport() {
    Map<String, BitSet> linesBySourcePath = new HashMap<>();
    // a class can have several entries
    BitSet classesNotInRepository = new BitSet();
    addLines(hits, linesBySourcePath, classesNotInRepository);
    for (SuiteSetupWindow.Hits setup = suiteSetupHits; setup != null; setup = setup.outer) {
      addLines(setup.hits, linesBySourcePath, classesNotInRepository);
    }
    addLines(enumerationHits, linesBySourcePath, classesNotInRepository);
    if (!classesNotInRepository.isEmpty()) {
      metrics.add(
          CiVisibilityCountMetric.CODE_COVERAGE_ERRORS,
          classesNotInRepository.cardinality(),
          CoverageErrorType.PATH);
      if (linesBySourcePath.isEmpty()) {
        warnNoSourceFileFound(classesNotInRepository.nextSetBit(0));
      }
    }

    List<TestReportFileEntry> entries = new ArrayList<>(linesBySourcePath.size());
    for (Map.Entry<String, BitSet> entry : linesBySourcePath.entrySet()) {
      entries.add(new TestReportFileEntry(entry.getKey(), entry.getValue()));
    }
    metrics.add(CiVisibilityDistributionMetric.CODE_COVERAGE_FILES, entries.size());
    return new TestReport(testSessionId, testSuiteId, testSpanId, entries);
  }

  /**
   * A test that ran code but has no line in any repository file points at a wrong repository root
   * or an empty repository index, which would otherwise leave every test without coverage,
   * silently.
   */
  private static void warnNoSourceFileFound(int classId) {
    if (!WARNED_NO_SOURCE_FILE_FOUND.compareAndSet(false, true)) {
      return;
    }
    InstrumentedClass instrumentedClass = ProbeRecorder.getInstrumentedClass(classId);
    log.warn(
        "Per-test line coverage could not find the source files of the classes a test ran, such as"
            + " {} ({}), among the repository's files, so the test reports no coverage. The"
            + " repository root may be wrong, or the repository could not be indexed. This is"
            + " logged once.",
        instrumentedClass != null ? instrumentedClass.name() : classId,
        instrumentedClass != null ? instrumentedClass.sourceFile() : null);
  }

  private void addLines(
      List<ClassHits> classHitsList,
      Map<String, BitSet> linesBySourcePath,
      BitSet classesNotInRepository) {
    for (ClassHits classHits : classHitsList) {
      // a test that runs code of a class is credited with the lines of its initializer
      boolean[] initProbes = ProbeRecorder.PROBES[classHits.classId];
      if (!sourceFiles.addLines(
          classHits.instrumentedClass, classHits.probes, initProbes, linesBySourcePath)) {
        classesNotInRepository.set(classHits.classId);
      }
    }
  }

  /** Sends the reports that their enumerations released, in carrier traces. Never throws. */
  private static void sendHeldReports(List<SuiteSetupWindow.HeldReport> released) {
    try {
      List<CoverageStore> carried = new ArrayList<>(released.size());
      for (SuiteSetupWindow.HeldReport report : released) {
        carried.add((HeldTestReport) report);
      }
      CoverageCarriers.write(AgentTracer.get(), "test_coverage", carried);
    } catch (Throwable error) {
      PatcherStats.add("probes: held coverage reports that could not be sent", released.size());
      CoverageErrors.log("send the code coverage reports", released.size() + " tests", error);
    }
  }

  /**
   * The report of a test that waits for the enumerations it is credited with to end, and the store
   * of the span that then carries it.
   */
  private static final class HeldTestReport extends SuiteSetupWindow.HeldReport
      implements CoverageStore {

    private final ProbeCoverageStore store;

    /** The probe words of the test's own hits, which the store keeps until the report is built. */
    private final long words;

    private boolean countedAsHeld; // guarded by the store's reportLock

    HeldTestReport(ProbeCoverageStore store, List<ClassHits> ownHits) {
      super(HELD_REPORT_SENDER);
      this.store = store;
      long ownWords = 0;
      for (ClassHits classHits : ownHits) {
        ownWords += classHits.probes.length;
      }
      this.words = ownWords;
    }

    /** Counts the report as held, until it is built. Holds the store's reportLock. */
    void count() {
      countedAsHeld = true;
      PatcherStats.count("probes: test reports held until their template's enumeration ended");
      PatcherStats.max("probes: peak test reports held at once", HELD_REPORTS.incrementAndGet());
      PatcherStats.max(
          "probes: peak probe words of held test reports at once", HELD_WORDS.addAndGet(words));
    }

    @Override
    public CoverageProbes getProbes() {
      return NoOpProbes.INSTANCE;
    }

    @Override
    public boolean report(DDTraceId testSessionId, Long testSuiteId, long testSpanId) {
      return true;
    }

    /** Stops counting the report as held, once. Holds the store's reportLock. */
    void countAsBuilt() {
      if (countedAsHeld) {
        countedAsHeld = false;
        HELD_REPORTS.decrementAndGet();
        HELD_WORDS.addAndGet(-words);
      }
    }

    @Nullable
    @Override
    public TestReport getReport() {
      return store.buildHeldReport(this);
    }
  }

  /** Creates one store per test. */
  public static final class Factory implements CoverageStore.Factory {

    private final CiVisibilityMetricCollector metrics;
    private final SourceFiles sourceFiles;

    public Factory(CiVisibilityMetricCollector metrics, SourcePathResolver sourcePathResolver) {
      this.metrics = metrics;
      this.sourceFiles = new SourceFiles(sourcePathResolver);
    }

    @Override
    public CoverageStore create(@Nullable TestIdentifier testIdentifier) {
      return new ProbeCoverageStore(metrics, sourceFiles, TestPreparationWindow.detach());
    }

    @Override
    public void reportShared(DDTraceId testSessionId) {
      TestPreparationWindow.discardConstructionHits();
      try {
        int held = SuiteSetupWindow.endRunningEnumerations();
        PatcherStats.add("probes: test reports held by enumerations that never ended", held);
      } catch (Throwable error) {
        CoverageErrors.log("send the held code coverage reports", "the session", error);
      }
      SharedCoverageReporter.report(sourceFiles, testSessionId);
      try {
        ProbeLosses.warnOnce();
      } catch (Throwable ignored) {
        // a warning that cannot be logged must not affect the build
      }
    }

    @Override
    public void setTotalProbeCount(String className, int totalProbeCount) {
      // probe counts are kept per class in ProbeRecorder
    }
  }
}
