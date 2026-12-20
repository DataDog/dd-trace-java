import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

class CollectResults {
  private static final int COUNTS_FAILED = 2;

  public static void main(String[] args) throws Exception {
    boolean countOnly = args.length > 0 && "--count-only".equals(args[0]);
    boolean countTests = countOnly || (args.length > 0 && "--counts".equals(args[0]));
    boolean verbose = countTests && args.length > 1 && "-v".equals(args[1]);
    int firstArg = verbose ? 2 : 1;
    if ((!countTests && args.length != 0) || args.length > firstArg + 4) {
      throw new IllegalArgumentException(
          "Usage: collect_results.sh [--counts|--count-only"
              + " [-v] [CATEGORY [JVM [RESULTS_DIR [OUTPUT_FILE]]]]]");
    }
    var resultsDir = Path.of(argument(args, firstArg + 2, "./results"));
    var continueOnFailure = Boolean.parseBoolean(System.getenv("CONTINUE_ON_FAILURE"));
    var collector =
        new ResultCollector(
            resultsDir,
            Path.of("workspace"),
            List.of(Path.of("workspace"), Path.of("buildSrc"), Path.of("build-logic")),
            continueOnFailure);

    if (!countOnly) {
      collector.collect(countTests);
    }
    if (!countTests) {
      return;
    }
    if (countOnly && !Files.isDirectory(resultsDir)) {
      System.out.println("Results directory not found: " + resultsDir);
      return;
    }

    var category = argument(args, firstArg, "unknown");
    var jvm = argument(args, firstArg + 1, "unknown");
    System.out.printf("Counting tests in %s for %s on JVM %s%n", resultsDir, category, jvm);
    try {
      var outputFile = Path.of(argument(args, firstArg + 3, "./test_counts.json"));
      TestCountSummary.write(collector.countTests(verbose), category, jvm, outputFile);
    } catch (Exception e) {
      if (countOnly) {
        throw e;
      }
      System.err.println("Could not write test counts for exported JUnit reports");
      e.printStackTrace(System.err);
      System.exit(COUNTS_FAILED);
    }
  }

  private static String argument(String[] args, int index, String defaultValue) {
    return index < args.length && !args[index].isEmpty() ? args[index] : defaultValue;
  }
}
