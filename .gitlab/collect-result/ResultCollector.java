import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

final class ResultCollector {
  private static final int[] AGGREGATED_NAME_FIELDS_FROM_END = {5, 2, 1};

  private final Path resultsDir;
  private final Path workspaceDir;
  private final List<Path> searchDirs;
  private final boolean continueOnFailure;
  private final SourceFileResolver sourceFileResolver;
  private final Map<Path, TestCounts> countsByTarget = new HashMap<>();

  ResultCollector(
      Path resultsDir, Path workspaceDir, List<Path> searchDirs, boolean continueOnFailure) {
    this.resultsDir = resultsDir;
    this.workspaceDir = workspaceDir;
    this.searchDirs = searchDirs;
    this.continueOnFailure = continueOnFailure;
    this.sourceFileResolver = new SourceFileResolver(workspaceDir);
  }

  void collect(boolean countTests) throws Exception {
    countsByTarget.clear();
    Files.createDirectories(resultsDir);
    Files.createDirectories(workspaceDir);

    var testResultDirs = findTestResultDirs();
    if (testResultDirs.isEmpty()) {
      System.err.println("No test results found");
    }
    if (continueOnFailure) {
      System.err.println("CONTINUE_ON_FAILURE=true: reporting all tests as skip");
    }

    System.err.println("Saving test results:");
    for (var sourceXml : findXmlFiles(testResultDirs)) {
      var targetXml = resultsDir.resolve(aggregatedFileName(sourceXml));
      var report = collect(sourceXml, targetXml);
      if (countTests) {
        // Two modules can produce the same target. Only the last writer's report survives.
        countsByTarget.put(targetXml, report.counts());
      }
    }
  }

  TestCounts countTests(boolean verbose) throws Exception {
    var total = TestCounts.ZERO;
    var reports = findXmlFiles(List.of(resultsDir));
    for (var path : reports) {
      if (verbose) {
        System.err.println("[count_tests] Processing file: " + path);
      }
      var counts = countsByTarget.get(path);
      total = total.plus(counts != null ? counts : CountTests.count(path));
    }
    if (verbose) {
      System.err.println("[count_tests] Processed " + reports.size() + " XML files");
    }
    return total;
  }

  private JUnitReport collect(Path sourceXml, Path targetXml) throws Exception {
    System.err.print("- " + toUnixString(sourceXml) + " as " + targetXml.getFileName());

    var report = JUnitReport.parse(sourceXml);
    var reportChangedBeforeFinalStatus = false;
    // Muzzle tests are synthetic and already carry their instrumentation module as the source.
    if (!isMuzzleResult(sourceXml)) {
      reportChangedBeforeFinalStatus =
          report.addFileAttribute(className -> sourceFileResolver.resolve(sourceXml, className));
    }
    // Before normalization: retried attempts are matched on raw classname#name (see
    // JUnitReport#tagRetriedAttempts) so distinct tests sharing a normalized name are not collapsed.
    report.tagRetriedAttempts();
    reportChangedBeforeFinalStatus |= report.normalizeStableTestNames();
    report.tagSyntheticFailures();
    // Flaky jobs (CONTINUE_ON_FAILURE=true) tolerate reported test failures. Record each test as
    // skip before assigning natural statuses (APMLP-1267).
    if (continueOnFailure) {
      report.tagAllAsSkipped();
    }
    report.tagFinalStatuses();
    report.write(targetXml);

    if (reportChangedBeforeFinalStatus) {
      System.err.print(" (non-stable test names detected)");
    }
    System.err.println();
    return report;
  }

  private List<Path> findTestResultDirs() throws IOException {
    var found = new ArrayList<Path>();
    for (var searchDir : searchDirs) {
      if (!Files.isDirectory(searchDir)) {
        continue;
      }
      try (var paths = Files.walk(searchDir)) {
        paths
            .filter(Files::isDirectory)
            .filter(path -> "test-results".equals(fileName(path)))
            .forEach(found::add);
      }
    }
    found.sort(Comparator.comparing(ResultCollector::toUnixString));
    return found;
  }

  private static List<Path> findXmlFiles(List<Path> testResultDirs) throws IOException {
    var found = new ArrayList<Path>();
    for (var testResultDir : testResultDirs) {
      try (Stream<Path> paths = Files.walk(testResultDir)) {
        paths
            .filter(Files::isRegularFile)
            .filter(path -> fileName(path).endsWith(".xml"))
            .forEach(found::add);
      } catch (UncheckedIOException e) {
        throw e.getCause();
      }
    }
    found.sort(Comparator.comparing(ResultCollector::toUnixString));
    return found;
  }

  private static String aggregatedFileName(Path sourceXml) {
    var normalized = sourceXml.normalize();
    var parts = new ArrayList<String>(AGGREGATED_NAME_FIELDS_FROM_END.length);
    var nameCount = normalized.getNameCount();
    for (var fieldFromEnd : AGGREGATED_NAME_FIELDS_FROM_END) {
      var index = nameCount - fieldFromEnd;
      if (index >= 0) {
        parts.add(normalized.getName(index).toString());
      }
    }
    return String.join("_", parts);
  }

  private static String fileName(Path path) {
    var fileName = path.getFileName();
    return fileName == null ? "" : fileName.toString();
  }

  private static boolean isMuzzleResult(Path sourceXml) {
    var parent = sourceXml.getParent();
    return parent != null && "muzzle".equals(fileName(parent));
  }

  static String toUnixString(Path path) {
    return path.toString().replace(path.getFileSystem().getSeparator(), "/");
  }
}
