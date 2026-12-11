package datadog.trace.civisibility.coverage.report;

import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import javax.annotation.Nonnull;

public final class LcovReportWriter {
  private LcovReportWriter() {
  }

  public static void write(Map<String, LinesCoverage> coverage, Writer out) throws IOException {
    Objects.requireNonNull(coverage, "coverage");
    Objects.requireNonNull(out, "out");

    Map<String, LinesCoverage> sorted =
        (coverage instanceof TreeMap) ? coverage : toTreeMap(coverage);

    for (Map.Entry<String, LinesCoverage> e : sorted.entrySet()) {
      String path = e.getKey();
      LinesCoverage lc = e.getValue();
      if (path == null || path.isEmpty()) {
        continue;
      }
      if (lc == null) {
        lc = new LinesCoverage();
      }

      out.write("SF:" + path + "\n");
      // branches found
      int brf = 0;
      // branches hit
      int brh = 0;
      for (
          int line = lc.executableLines.nextSetBit(1);
          line >= 0;
          line = lc.executableLines.nextSetBit(line + 1)) {
        // skip bit 0
        boolean executed = lc.coveredLines.get(line);
        boolean partial = lc.partiallyCoveredLines.get(line);
        LinesCoverage.Branches branches = lc.branches.get(line);
        // Suppress incomplete branch counts on lines that are fully covered (e.g. merged from a
        // shared source file compiled into multiple modules) so LCOV readers do not reclassify
        // them as partial, and so multi-module output is independent of merge order.
        if (branches != null && (partial || !executed || branches.covered >= branches.total)) {
          for (int branch = 0; branch < branches.total; branch++) {
            // "-" means the line holding the branch was never executed
            String taken = branch < branches.covered ? "1" : (executed ? "0" : "-");
            out.write("BRDA:" + line + ",0," + branch + "," + taken + "\n");
          }
          brf += branches.total;
          brh += branches.covered;
        }
        if (partial
            && executed
            && (branches == null || branches.covered == 0 || branches.covered == branches.total)) {
          // JaCoCo calls a line partly covered when some of its instructions were missed too
          // (e.g. an exception left it half-way), not only its branches. LCOV has no line status,
          // and readers infer partial lines from BRDA records with both taken and not-taken
          // branches. Writing an exception block ("e" prefix, as lcov 2 does, using block 1 so
          // it stays distinct from real branches in block 0) with one taken and one not-taken
          // branch keeps such lines partly covered, as in JaCoCo's XML report.
          out.write("BRDA:" + line + ",e1,0,1\n");
          out.write("BRDA:" + line + ",e1,1,0\n");
          brf += 2;
          brh += 1;
        }
      }
      if (brf > 0) {
        out.write("BRF:" + brf + "\n");
        out.write("BRH:" + brh + "\n");
      }
      // lines found (instrumented)
      int lf = 0;
      // lines hit (executed at least once)
      int lh = 0;

      for (
          int line = lc.executableLines.nextSetBit(1);
          line >= 0;
          line = lc.executableLines.nextSetBit(line + 1)) {
        // skip bit 0
        lf++;
        int count = lc.coveredLines.get(line) ? 1 : 0;
        lh += count;
        out.write("DA:" + line + "," + count + "\n");
      }

      out.write("LH:" + lh + "\n");
      out.write("LF:" + lf + "\n");
      out.write("end_of_record\n");
    }
  }

  @Nonnull
  private static TreeMap<String, LinesCoverage> toTreeMap(Map<String, LinesCoverage> coverage) {
    TreeMap<String, LinesCoverage> treeMap = new TreeMap<>();
    for (Map.Entry<String, LinesCoverage> e : coverage.entrySet()) {
      if (e.getKey() == null) {
        continue;
      }
      treeMap.put(e.getKey(), e.getValue());
    }
    return treeMap;
  }

  public static String toString(Map<String, LinesCoverage> coverage) {
    try {
      StringWriter sw = new StringWriter();
      write(coverage, sw);
      return sw.toString();
    } catch (IOException ioe) {
      throw new UncheckedIOException(ioe);
    }
  }
}
