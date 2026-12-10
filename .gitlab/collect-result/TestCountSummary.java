import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Locale;

final class TestCountSummary {
  private static final String BOLD = "\033[1m";
  private static final String GREEN = "\033[32m";
  private static final String RED = "\033[31m";
  private static final String YELLOW = "\033[33m";
  private static final String CYAN = "\033[36m";
  private static final String GRAY = "\033[90m";
  private static final String RESET = "\033[0m";

  private TestCountSummary() {}

  static void write(TestCounts counts, String category, String jvm, Path outputFile)
      throws IOException {
    var passed = counts.tests() - counts.failures() - counts.errors() - counts.skipped();
    var jobStatus = env("CI_JOB_STATUS", "unknown");
    boolean jobFailed = "failed".equals(jobStatus);
    var statusColor = jobFailed ? RED : GREEN;
    System.out.printf("%s%sTest counts for %s on JVM %s:%s%n", CYAN, BOLD, category, jvm, RESET);
    System.out.printf("  %sTotal:%s   %d%n", BOLD, RESET, counts.tests());
    System.out.printf("  %sPassed:%s  %d%n", GREEN, RESET, passed);
    System.out.printf(
        "  %sFailed:%s  %d%n", counts.failures() > 0 ? RED : GRAY, RESET, counts.failures());
    System.out.printf(
        "  %sErrors:%s  %d%n", counts.errors() > 0 ? RED : GRAY, RESET, counts.errors());
    System.out.printf(
        "  %sSkipped:%s %d%n", counts.skipped() > 0 ? YELLOW : GRAY, RESET, counts.skipped());
    System.out.printf(
        "%n%s%sCI Job Status:%s %s%s%s%n", statusColor, BOLD, RESET, statusColor, jobStatus, RESET);

    Files.writeString(
        outputFile,
        String.format(
            Locale.ROOT,
            """
            {
              "test_category": %s,
              "jvm_version": %s,
              "ci_job_name": %s,
              "ci_job_id": %s,
              "ci_pipeline_id": %s,
              "ci_commit_sha": %s,
              "ci_commit_branch": %s,
              "ci_node_index": %s,
              "ci_node_total": %s,
              "ci_job_status": %s,
              "job_failed": %b,
              "total_tests": %d,
              "passed_tests": %d,
              "failed_tests": %d,
              "error_tests": %d,
              "skipped_tests": %d,
              "timestamp": %s
            }
            """,
            jsonString(category),
            jsonString(jvm),
            jsonString(env("CI_JOB_NAME", "unknown")),
            jsonString(env("CI_JOB_ID", "unknown")),
            jsonString(env("CI_PIPELINE_ID", "unknown")),
            jsonString(env("CI_COMMIT_SHA", "unknown")),
            jsonString(env("CI_COMMIT_BRANCH", "unknown")),
            jsonString(env("CI_NODE_INDEX", "1")),
            jsonString(env("CI_NODE_TOTAL", "1")),
            jsonString(jobStatus),
            jobFailed,
            counts.tests(),
            passed,
            counts.failures(),
            counts.errors(),
            counts.skipped(),
            jsonString(Instant.now().truncatedTo(ChronoUnit.SECONDS).toString())));
    System.out.println("Test count output written to " + outputFile);
  }

  private static String env(String name, String defaultValue) {
    var value = System.getenv(name);
    return value == null || value.isEmpty() ? defaultValue : value;
  }

  private static String jsonString(String value) {
    var quoted = new StringBuilder(value.length() + 2).append('"');
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '"' || c == '\\') {
        quoted.append('\\').append(c);
      } else if (c < ' ') {
        quoted.append("\\u").append(HexFormat.of().toHexDigits(c));
      } else {
        quoted.append(c);
      }
    }
    return quoted.append('"').toString();
  }
}
