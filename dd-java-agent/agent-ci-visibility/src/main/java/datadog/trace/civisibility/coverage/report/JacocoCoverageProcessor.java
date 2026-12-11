package datadog.trace.civisibility.coverage.report;

import datadog.trace.api.Config;
import datadog.trace.api.civisibility.domain.BuildModuleLayout;
import datadog.trace.api.civisibility.domain.SourceSet;
import datadog.trace.civisibility.config.ExecutionSettings;
import datadog.trace.civisibility.domain.buildsystem.ModuleSignalRouter;
import datadog.trace.civisibility.ipc.AckResponse;
import datadog.trace.civisibility.ipc.ModuleCoverageDataJacoco;
import datadog.trace.civisibility.ipc.SignalResponse;
import datadog.trace.civisibility.ipc.SignalType;
import datadog.trace.civisibility.source.index.PackageResolver;
import datadog.trace.civisibility.source.index.RepoIndex;
import datadog.trace.civisibility.source.index.RepoIndexProvider;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import javax.annotation.concurrent.GuardedBy;
import org.jacoco.core.analysis.Analyzer;
import org.jacoco.core.analysis.CoverageBuilder;
import org.jacoco.core.analysis.IBundleCoverage;
import org.jacoco.core.analysis.IClassCoverage;
import org.jacoco.core.analysis.ICounter;
import org.jacoco.core.analysis.ILine;
import org.jacoco.core.analysis.IPackageCoverage;
import org.jacoco.core.analysis.ISourceFileCoverage;
import org.jacoco.core.analysis.ISourceNode;
import org.jacoco.core.data.ExecutionDataReader;
import org.jacoco.core.data.ExecutionDataStore;
import org.jacoco.core.data.SessionInfoStore;
import org.jacoco.report.FileMultiReportOutput;
import org.jacoco.report.IReportGroupVisitor;
import org.jacoco.report.IReportVisitor;
import org.jacoco.report.ISourceFileLocator;
import org.jacoco.report.InputStreamSourceFileLocator;
import org.jacoco.report.html.HTMLFormatter;
import org.jacoco.report.xml.XMLFormatter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Processes Jacoco coverage data.
 *
 * <p>Classes are analyzed module by module, so that two modules can have classes with the same
 * name. The coverage of all modules is then merged by source file path (relative to the repository
 * root) into one LCOV report, which is what is uploaded.
 */
public class JacocoCoverageProcessor implements CoverageProcessor {
  public static final class Factory implements CoverageProcessor.Factory<JacocoCoverageProcessor> {
    private final Config config;
    private final RepoIndexProvider repoIndexProvider;
    private final CoverageReportUploader coverageReportUploader;
    @Nullable
    private final String repoRoot;
    private final ModuleSignalRouter moduleSignalRouter;
    private final PackageResolver packageResolver;

    public Factory(
        Config config,
        RepoIndexProvider repoIndexProvider,
        CoverageReportUploader coverageReportUploader,
        @Nullable String repoRoot,
        ModuleSignalRouter moduleSignalRouter,
        PackageResolver packageResolver
    ) {
      this.config = config;
      this.repoIndexProvider = repoIndexProvider;
      this.coverageReportUploader = coverageReportUploader;
      this.repoRoot = repoRoot;
      this.moduleSignalRouter = moduleSignalRouter;
      this.packageResolver = packageResolver;
    }

    @Override
    public JacocoCoverageProcessor sessionCoverage(long sessionId) {
      return new JacocoCoverageProcessor(
          config,
          repoIndexProvider,
          coverageReportUploader,
          repoRoot,
          packageResolver,
          sessionId
      );
    }

    @Override
    public JacocoCoverageProcessor moduleCoverage(
        long moduleId,
        @Nullable BuildModuleLayout moduleLayout,
        ExecutionSettings executionSettings,
        JacocoCoverageProcessor sessionCoverage
    ) {
      return new JacocoCoverageProcessor(
          config,
          repoIndexProvider,
          null, // do not upload coverage reports for individual modules
          executionSettings,
          repoRoot,
          packageResolver,
          moduleId,
          moduleLayout,
          moduleSignalRouter,
          sessionCoverage
      );
    }
  }

  private static final Logger LOGGER = LoggerFactory.getLogger(JacocoCoverageProcessor.class);
  @Nullable
  private final JacocoCoverageProcessor parent;
  private final Config config;
  private final RepoIndexProvider repoIndexProvider;
  @Nullable
  private final CoverageReportUploader coverageReportUploader;
  @Nullable
  private final String repoRoot;
  private final PackageResolver packageResolver;
  private final long eventId;
  private final Object coverageDataLock = new Object();
  @GuardedBy("coverageDataLock")
  private final ExecutionDataStore coverageData = new ExecutionDataStore();
  @GuardedBy("coverageDataLock")
  private final Map<String, BitSet> backendCoverageData = new HashMap<>();
  /**
   * Compiled classes folders of every module mapped to the module's source roots. A session gets
   * the layouts of all its modules, a module only its own.
   */
  @GuardedBy("coverageDataLock")
  private final Map<Set<File>, Set<File>> moduleLayouts = new LinkedHashMap<>();

  private JacocoCoverageProcessor(
      Config config,
      RepoIndexProvider repoIndexProvider,
      @Nullable CoverageReportUploader coverageReportUploader,
      @Nullable String repoRoot,
      PackageResolver packageResolver,
      long sessionId
  ) {
    this.parent = null;
    this.config = config;
    this.repoIndexProvider = repoIndexProvider;
    this.coverageReportUploader = coverageReportUploader;
    this.repoRoot = repoRoot;
    this.packageResolver = packageResolver;
    this.eventId = sessionId;
  }

  private JacocoCoverageProcessor(
      Config config,
      RepoIndexProvider repoIndexProvider,
      @Nullable CoverageReportUploader coverageReportUploader,
      ExecutionSettings executionSettings,
      @Nullable String repoRoot,
      PackageResolver packageResolver,
      long moduleId,
      @Nullable BuildModuleLayout moduleLayout,
      ModuleSignalRouter moduleSignalRouter,
      @Nonnull JacocoCoverageProcessor parent
  ) {
    this.parent = parent;
    this.config = config;
    this.repoIndexProvider = repoIndexProvider;
    this.coverageReportUploader = coverageReportUploader;
    this.repoRoot = repoRoot;
    this.packageResolver = packageResolver;
    this.eventId = moduleId;

    if (executionSettings.isTestSkippingEnabled()) {
      // this is the data that would've been covered if we ran all the skippable tests
      addBackendCoverageData(executionSettings.getSkippableTestsCoverage());
    }

    addModuleLayout(moduleLayout);
    moduleSignalRouter.registerModuleHandler(
        moduleId,
        SignalType.MODULE_COVERAGE_DATA_JACOCO,
        this::addCoverageData
    );
  }

  private void addModuleLayout(@Nullable BuildModuleLayout moduleLayout) {
    if (moduleLayout == null) {
      LOGGER.debug("Received null module layout, will not be able to calculate coverage");
      return;
    }
    Set<File> classesDirs = new TreeSet<>();
    Set<File> sourceDirs = new LinkedHashSet<>();
    for (SourceSet sourceSet : moduleLayout.getSourceSets()) {
      if (sourceSet.getType() == SourceSet.Type.TEST) {
        // test sources should not be considered when calculating code coverage percentage
        continue;
      }
      classesDirs.addAll(sourceSet.getDestinations());
      sourceDirs.addAll(sourceSet.getSources());
    }
    if (!classesDirs.isEmpty()) {
      synchronized (coverageDataLock) {
        // several test tasks of one module (e.g. Surefire and Failsafe) share one layout
        moduleLayouts
          .computeIfAbsent(classesDirs, k -> new LinkedHashSet<>())
          .addAll(sourceDirs);
      }
    }
    if (parent != null) {
      parent.addModuleLayout(moduleLayout);
    }
  }

  /**
   * Handles skipped tests' coverage data received from the backend
   */
  private void addBackendCoverageData(@Nonnull Map<String, BitSet> skippableTestsCoverage) {
    synchronized (coverageDataLock) {
      for (Map.Entry<String, BitSet> e : skippableTestsCoverage.entrySet()) {
        backendCoverageData.merge(e.getKey(), e.getValue(), JacocoCoverageProcessor::mergeBitSets);
      }
    }
    if (parent != null) {
      parent.addBackendCoverageData(skippableTestsCoverage);
    }
  }

  private static BitSet mergeBitSets(BitSet a, BitSet b) {
    // we need to create a instance to avoid sharing objects between modules and session
    BitSet merged = new BitSet(Math.max(a.size(), b.size()));
    merged.or(a);
    merged.or(b);
    return merged;
  }

  /**
   * Handles executed tests' coverage data received from a JVM that ran tests
   */
  private SignalResponse addCoverageData(ModuleCoverageDataJacoco moduleCoverageData) {
    byte[] rawCoverageData = moduleCoverageData.getCoverageData();
    ExecutionDataStore parsedCoverageData = parseCoverageData(rawCoverageData);
    if (parsedCoverageData != null) {
      synchronized (coverageDataLock) {
        // add received coverage data to aggregated coverage data
        parsedCoverageData.accept(coverageData);
      }
    }

    if (parent != null) {
      // it is important that modules and sessions each parse their own instances of
      // ExecutionDataStore and not share them:
      // ExecutionData instances that reside inside the store are mutable,
      // and modifying an ExecutionData in one module is going
      // to be visible in another module
      // (see internal implementation of org.jacoco.core.data.ExecutionDataStore.accept)
      parent.addCoverageData(moduleCoverageData);
    }

    return AckResponse.INSTANCE;
  }

  private static ExecutionDataStore parseCoverageData(byte[] rawCoverageData) {
    if (rawCoverageData == null) {
      return null;
    }
    try {
      SessionInfoStore sessionInfoStore = new SessionInfoStore();
      ExecutionDataStore executionDataStore = new ExecutionDataStore();

      ByteArrayInputStream input = new ByteArrayInputStream(rawCoverageData);
      ExecutionDataReader dataReader = new ExecutionDataReader(input);
      dataReader.setSessionInfoVisitor(sessionInfoStore);
      dataReader.setExecutionDataVisitor(executionDataStore);
      dataReader.read();

      return executionDataStore;
    } catch (Exception e) {
      LOGGER.error("Error while parsing coverage data", e);
      return null;
    }
  }

  @Override
  @Nullable
  public Long processCoverageData() {
    List<ModuleBundle> moduleBundles = buildCoverageBundles();
    if (moduleBundles == null) {
      return null;
    }

    MergedCoverage mergedCoverage = mergeCoverage(moduleBundles);

    File coverageReportFolder = getCoverageReportFolder();
    if (coverageReportFolder != null) {
      dumpCoverageReport(moduleBundles, mergedCoverage, coverageReportFolder);
    }

    uploadCoverageReport(mergedCoverage.byRepoPath);
    return mergedCoverage.getCoveragePercentage();
  }

  /**
   * The coverage of one module's classes, and where to find their sources.
   */
  private static final class ModuleBundle {
    private final IBundleCoverage bundle;
    private final Collection<File> sourceDirs;

    private ModuleBundle(IBundleCoverage bundle, Collection<File> sourceDirs) {
      this.bundle = bundle;
      this.sourceDirs = sourceDirs;
    }
  }

  @Nullable
  private List<ModuleBundle> buildCoverageBundles() {
    synchronized (coverageDataLock) {
      if (coverageData.getContents().isEmpty()) {
        return null;
      }

      List<ModuleBundle> moduleBundles = new ArrayList<>(moduleLayouts.size());
      for (Map.Entry<Set<File>, Set<File>> e : moduleLayouts.entrySet()) {
        Set<File> classesDirs = e.getKey();
        IBundleCoverage bundle = buildCoverageBundle(classesDirs);
        if (bundle != null) {
          moduleBundles.add(new ModuleBundle(bundle, e.getValue()));
        }
      }
      return moduleBundles;
    }
  }

  /**
   * Analyzes the classes of one module. Classes with the same name in different modules are
   * analyzed separately, each against its own execution data (execution data is keyed by class ID,
   * which is a hash of the class bytes).
   */
  @GuardedBy("coverageDataLock")
  @Nullable
  private IBundleCoverage buildCoverageBundle(Set<File> classesDirs) {
    try {
      ClashSkippingCoverageBuilder coverageBuilder = new ClashSkippingCoverageBuilder();
      Analyzer analyzer = new Analyzer(coverageData, coverageBuilder);
      for (File classesDir : classesDirs) {
        if (classesDir.exists()) {
          analyzer.analyzeAll(classesDir);
        }
      }
      if (!coverageBuilder.skippedClasses.isEmpty()) {
        LOGGER.warn(
            "Classes folders {} have several different classes with the same name, "
            + "left out of the coverage report: {}",
            classesDirs,
            coverageBuilder.skippedClasses
        );
      }
      return coverageBuilder.getBundle(getBundleName(classesDirs));
    } catch (Exception e) {
      LOGGER.error("Error while creating coverage bundle for {}", classesDirs, e);
      return null;
    }
  }

  private String getBundleName(Set<File> classesDirs) {
    File firstDir = classesDirs.iterator().next();
    String path = firstDir.getAbsolutePath();
    if (repoRoot != null && path.startsWith(repoRoot)) {
      String relativePath = path.substring(repoRoot.length());
      while (relativePath.startsWith(File.separator)) {
        relativePath = relativePath.substring(1);
      }
      return relativePath.isEmpty() ? path : relativePath;
    }
    return path;
  }

  /**
   * A class that has the same name as a class already analyzed in the same module, but different
   * bytes, makes {@link CoverageBuilder} throw, which would lose the whole report. This builder
   * skips such classes instead.
   */
  private static final class ClashSkippingCoverageBuilder extends CoverageBuilder {
    private final Map<String, Long> classIds = new HashMap<>();
    private final List<String> skippedClasses = new ArrayList<>();

    @Override
    public void visitCoverage(IClassCoverage coverage) {
      String name = coverage.getName();
      Long existingId = classIds.putIfAbsent(name, coverage.getId());
      if (existingId != null && existingId != coverage.getId()) {
        skippedClasses.add(name);
        return;
      }
      super.visitCoverage(coverage);
    }
  }

  private static final class MergedCoverage {
    /**
     * Coverage of the source files that were resolved, by path relative to the repo root.
     */
    private final Map<String, LinesCoverage> byRepoPath = new TreeMap<>();
    /**
     * Coverage of the source files that could not be resolved (typically generated sources). They
     * are not uploaded, but count in the coverage percentage.
     */
    private final List<LinesCoverage> unresolved = new ArrayList<>();

    private long getCoveragePercentage() {
      int coveredLines = 0;
      int totalLines = 0;
      for (LinesCoverage linesCoverage : byRepoPath.values()) {
        coveredLines += countCoveredLines(linesCoverage);
        totalLines += linesCoverage.executableLines.cardinality();
      }
      for (LinesCoverage linesCoverage : unresolved) {
        coveredLines += countCoveredLines(linesCoverage);
        totalLines += linesCoverage.executableLines.cardinality();
      }
      return Math.round((100d * coveredLines) / totalLines);
    }

    private static int countCoveredLines(LinesCoverage linesCoverage) {
      return linesCoverage.fullyCoveredLines().cardinality();
    }
  }

  /**
   * Merges the coverage of all modules by source file path, and adds the coverage of the tests
   * skipped by ITR (received from the backend). A source file compiled into several modules is
   * counted once.
   */
  private MergedCoverage mergeCoverage(List<ModuleBundle> moduleBundles) {
    Map<String, BitSet> backendCoverage;
    synchronized (coverageDataLock) {
      backendCoverage = new HashMap<>(backendCoverageData);
    }

    MergedCoverage merged = new MergedCoverage();
    List<String> unresolvedFiles = new ArrayList<>();
    for (ModuleBundle moduleBundle : moduleBundles) {
      ModuleSourceResolver sourceResolver =
          new ModuleSourceResolver(moduleBundle.sourceDirs, repoRoot, packageResolver);
      for (IPackageCoverage packageCoverage : moduleBundle.bundle.getPackages()) {
        for (IClassCoverage classCoverage : packageCoverage.getClasses()) {
          if (classCoverage.getSourceFileName() == null) {
            merged.unresolved.add(getLinesCoverage(classCoverage));
          }
        }
        for (ISourceFileCoverage sourceFile : packageCoverage.getSourceFiles()) {
          LinesCoverage linesCoverage = getLinesCoverage(sourceFile);
          String packageName = sourceFile.getPackageName();
          String fileName = sourceFile.getName();
          String repoPath = sourceResolver.resolve(packageName, fileName);
          if (repoPath == null) {
            unresolvedFiles.add(packageName.isEmpty() ? fileName : packageName + "/" + fileName);
            merged.unresolved.add(linesCoverage);
            continue;
          }
          LinesCoverage existing = merged.byRepoPath.get(repoPath);
          if (existing != null) {
            existing.merge(linesCoverage);
          } else {
            merged.byRepoPath.put(repoPath, linesCoverage);
          }
        }
      }
    }

    if (!unresolvedFiles.isEmpty()) {
      LOGGER.warn(
          "Could not find {} source file(s) in their modules' source roots, "
          + "left out of the coverage report (expected for generated sources): {}",
          unresolvedFiles.size(),
          unresolvedFiles.size() <= 10 ? unresolvedFiles : unresolvedFiles.subList(0, 10)
      );
      LOGGER.debug("All source files left out of the coverage report: {}", unresolvedFiles);
    }
    // backendCoverage contains data for all modules in the repo,
    // but the bundles only have source files that are relevant for the given module/session,
    // so we are not taking into account any backend coverage that is not relevant
    if (!backendCoverage.isEmpty()) {
      for (Map.Entry<String, LinesCoverage> e : merged.byRepoPath.entrySet()) {
        BitSet skippedTestsCoverage = backendCoverage.get(e.getKey());
        if (skippedTestsCoverage != null) {
          LinesCoverage linesCoverage = e.getValue();
          linesCoverage.coveredLines.or(skippedTestsCoverage);
          // Backend ITR coverage carries line hits only, not branch or instruction outcomes.
          // Clear partial-line flags and drop incomplete local branch counts on backfilled lines
          // so Datadog does not classify a backfilled line as partially covered.
          for (
              int line = skippedTestsCoverage.nextSetBit(0);
              line >= 0;
              line = skippedTestsCoverage.nextSetBit(line + 1)) {
            linesCoverage.partiallyCoveredLines.clear(line);
            LinesCoverage.Branches branches = linesCoverage.branches.get(line);
            if (branches != null && branches.covered < branches.total) {
              linesCoverage.branches.remove(line);
            }
            if (line == Integer.MAX_VALUE) {
              break;
            }
          }
        }
      }
    }
    return merged;
  }

  private static LinesCoverage getLinesCoverage(ISourceNode coverage) {
    LinesCoverage linesCoverage = new LinesCoverage();

    int firstLine = coverage.getFirstLine();
    if (firstLine == -1) {
      return linesCoverage;
    }

    int lastLine = coverage.getLastLine();
    for (int lineIdx = firstLine; lineIdx <= lastLine; lineIdx++) {
      ILine line = coverage.getLine(lineIdx);
      int status = line.getStatus();
      if (status == ICounter.EMPTY) {
        continue;
      }
      linesCoverage.executableLines.set(lineIdx);
      if (status == ICounter.FULLY_COVERED || status == ICounter.PARTLY_COVERED) {
        linesCoverage.coveredLines.set(lineIdx);
      }
      if (status == ICounter.PARTLY_COVERED) {
        linesCoverage.partiallyCoveredLines.set(lineIdx);
      }
      ICounter branchCounter = line.getBranchCounter();
      if (branchCounter.getTotalCount() > 0) {
        linesCoverage.branches.put(
            lineIdx,
            new LinesCoverage.Branches(
                branchCounter.getTotalCount(),
                branchCounter.getCoveredCount()
            )
        );
      }
    }

    return linesCoverage;
  }

  private File getCoverageReportFolder() {
    String coverageReportDumpDir = config.getCiVisibilityCodeCoverageReportDumpDir();
    if (coverageReportDumpDir != null) {
      return Paths
        .get(
            coverageReportDumpDir,
            (parent == null ? "session" : "module") + "-" + eventId,
            "aggregated"
        )
        .toAbsolutePath()
        .toFile();
    } else {
      return null;
    }
  }

  private void dumpCoverageReport(
      List<ModuleBundle> moduleBundles,
      MergedCoverage mergedCoverage,
      File reportFolder
  ) {
    if (!reportFolder.exists() && !reportFolder.mkdirs()) {
      LOGGER.debug("Skipping report generation, could not create report dir: {}", reportFolder);
      return;
    }
    try {
      final HTMLFormatter htmlFormatter = new HTMLFormatter();
      final IReportVisitor htmlVisitor =
          htmlFormatter.createVisitor(new FileMultiReportOutput(reportFolder));
      visitBundles(htmlVisitor, moduleBundles);

      File xmlReport = new File(reportFolder, "jacoco.xml");
      try (FileOutputStream xmlReportStream = new FileOutputStream(xmlReport)) {
        XMLFormatter xmlFormatter = new XMLFormatter();
        IReportVisitor xmlVisitor = xmlFormatter.createVisitor(xmlReportStream);
        visitBundles(xmlVisitor, moduleBundles);
      }

      File lcovReport = new File(reportFolder, "lcov.info");
      try (Writer lcovWriter =
          new OutputStreamWriter(new FileOutputStream(lcovReport), StandardCharsets.UTF_8)) {
        LcovReportWriter.write(mergedCoverage.byRepoPath, lcovWriter);
      }
    } catch (Exception e) {
      LOGGER.error("Error while creating report in {}", reportFolder, e);
    }
  }

  /**
   * Writes one bundle as is, or several as one group per module (like report-aggregate).
   */
  private void visitBundles(IReportVisitor visitor, List<ModuleBundle> moduleBundles)
      throws IOException {
    visitor.visitInfo(Collections.emptyList(), Collections.emptyList());
    if (moduleBundles.size() == 1) {
      visitor.visitBundle(moduleBundles.get(0).bundle, createSourceFileLocator());
    } else {
      IReportGroupVisitor sessionGroup = visitor.visitGroup("Session coverage data");
      for (ModuleBundle moduleBundle : moduleBundles) {
        sessionGroup.visitBundle(moduleBundle.bundle, createSourceFileLocator());
      }
    }
    visitor.visitEnd();
  }

  private ISourceFileLocator createSourceFileLocator() {
    return repoRoot != null
        ? new RepoIndexFileLocator(repoIndexProvider.getIndex(), repoRoot)
        : NoOpFileLocator.INSTANCE;
  }

  private static final class RepoIndexFileLocator extends InputStreamSourceFileLocator {
    private final RepoIndex repoIndex;
    @Nonnull
    private final String repoRoot;

    private RepoIndexFileLocator(RepoIndex repoIndex, @Nonnull String repoRoot) {
      super("utf-8", 4);
      this.repoIndex = repoIndex;
      this.repoRoot = repoRoot;
    }

    @Override
    protected InputStream getSourceStream(String path) throws IOException {
      Collection<String> relativePaths = repoIndex.getSourcePaths(path);
      if (relativePaths.size() != 1) {
        LOGGER.debug("Could not resolve source for path {}", path);
        return null;
      }
      String relativePath = relativePaths.iterator().next();
      String absolutePath =
          repoRoot + (!repoRoot.endsWith(File.separator) ? File.separator : "") + relativePath;
      return new BufferedInputStream(Files.newInputStream(Paths.get(absolutePath)));
    }
  }

  private static final class NoOpFileLocator implements ISourceFileLocator {
    private static final NoOpFileLocator INSTANCE = new NoOpFileLocator();

    private NoOpFileLocator() {
    }

    @Override
    public Reader getSourceFile(String s, String s1) {
      return null;
    }

    @Override
    public int getTabWidth() {
      return 0;
    }
  }

  /**
   * Uploads the merged report as LCOV. LCOV keys coverage by file path, so files with the same
   * package and name in different modules stay apart in the backend (JaCoCo's XML report keys them
   * by package and file name only).
   */
  private void uploadCoverageReport(Map<String, LinesCoverage> coverageByRepoPath) {
    if (coverageReportUploader == null) {
      return;
    }
    if (coverageByRepoPath.isEmpty()) {
      LOGGER.warn("No source files could be resolved, coverage report will not be uploaded");
      return;
    }

    String lcovReport = LcovReportWriter.toString(coverageByRepoPath);
    try {
      coverageReportUploader.upload(
          "lcov",
          new ByteArrayInputStream(lcovReport.getBytes(StandardCharsets.UTF_8))
      );
    } catch (IOException e) {
      LOGGER.error("Error while uploading coverage report", e);
    }
  }
}
